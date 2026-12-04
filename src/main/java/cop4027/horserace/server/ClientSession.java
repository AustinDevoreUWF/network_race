package cop4027.horserace.server;

import cop4027.horserace.shared.LineChannel;
import cop4027.horserace.shared.Protocol;
import cop4027.horserace.shared.Protocol.Message;
import cop4027.horserace.shared.Protocol.Request;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

// Used AI for small error fixes and comments
/** Reads requests and serializes outgoing messages for one TCP connection. */
final class ClientSession implements AutoCloseable {
    private static final int OUTBOX_CAPACITY = 128;

    private final Socket socket;
    private final RaceGame game;
    private final Consumer<ClientSession> onClose;
    private final BlockingQueue<Message> outbox = new ArrayBlockingQueue<>(OUTBOX_CAPACITY);
    private final AtomicBoolean closing = new AtomicBoolean();
    private final Thread reader = Thread.ofVirtual().name("client-request-reader").unstarted(this::readRequests);
    private volatile Thread sender;

    ClientSession(Socket socket, RaceGame game, Consumer<ClientSession> onClose) {
        this.socket = socket;
        this.game = game;
        this.onClose = onClose;
    }

    void start() {
        reader.start();
    }

    private void enqueue(Message message) {
        if (!closing.get() && !outbox.offer(message) && closing.compareAndSet(false, true)) {
            // A full outbox disconnects this peer. The game monitor never waits for the socket.
            Thread.startVirtualThread(this::closeTransport);
        }
    }

    private void readRequests() {
        long clientId = 0;
        try {
            socket.setTcpNoDelay(true);
            LineChannel channel = new LineChannel(socket);
            clientId = game.join(this::enqueue);
            sender = Thread.ofVirtual().name("client-update-sender").unstarted(() -> sendUpdates(channel));
            sender.start();

            while (!closing.get()) {
                Request request;
                try {
                    String line = channel.read();
                    if (line == null) {
                        break;
                    }
                    request = Protocol.decodeRequest(line);
                } catch (LineChannel.LongLineException | IllegalArgumentException badRequest) {
                    game.reject(clientId, badRequest.getMessage());
                    continue;
                }
                if (request instanceof Protocol.RoundRequest roundRequest) {
                    game.handle(clientId, roundRequest);
                } else {
                    break;
                }
            }
        } catch (IOException | IllegalStateException disconnected) {
            // A closed peer or closing server ends this session only.
        } finally {
            if (clientId != 0) {
                game.leave(clientId);
            }
            close();
        }
    }

    private void sendUpdates(LineChannel channel) {
        try {
            while (!closing.get()) {
                channel.write(Protocol.encodeMessage(outbox.take()));
            }
        } catch (IOException writeFailed) {
            close();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if (closing.compareAndSet(false, true)) {
            closeTransport();
        }
    }

    private void closeTransport() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The transport is being discarded.
        } finally {
            if (Thread.currentThread() != reader) {
                reader.interrupt();
            }
            Thread writer = sender;
            if (writer != null && Thread.currentThread() != writer) {
                writer.interrupt();
            }
            onClose.accept(this);
        }
    }
}

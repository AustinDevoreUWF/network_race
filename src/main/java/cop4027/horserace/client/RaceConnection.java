package cop4027.horserace.client;

import cop4027.horserace.shared.LineChannel;
import cop4027.horserace.shared.Protocol;
import cop4027.horserace.shared.Protocol.Message;
import cop4027.horserace.shared.Protocol.Request;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicReference;

//used Ai to help debug this file, add comments, and help me with the connection logic

/** Background TCP connection for one client window. Each instance is single-use. */
public final class RaceConnection implements AutoCloseable {
    private static final int CONNECT_TIMEOUT_MILLIS = 4000;
    private static final int OUTBOX_CAPACITY = 32;

    /** Callbacks run in order on the reader thread and should return promptly. */
    public interface Listener {
        void onMessage(Message message);
        void onClosed(String status);
    }

    private final String host;
    private final int port;
    private final Listener listener;
    private final Socket socket = new Socket();
    private final BlockingQueue<Request> outbox = new ArrayBlockingQueue<>(OUTBOX_CAPACITY);
    private final AtomicReference<String> stopReason = new AtomicReference<>();
    private final Thread reader = Thread.ofVirtual().name("race-client-reader").unstarted(this::readUpdates);
    private volatile Thread sender;
    private volatile boolean connected;

    public RaceConnection(String host, int port, Listener listener) {
        this.host = Objects.requireNonNull(host).strip();
        if (this.host.isEmpty() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Enter a host and a port from 1 through 65535.");
        }
        this.port = port;
        this.listener = Objects.requireNonNull(listener);
    }

    /** Store the connection in the UI before calling this method once. */
    public void start() {
        reader.start();
    }

    /** Queues a request for the sender. False means it was not queued. */
    public boolean send(Request request) {
        Objects.requireNonNull(request);
        return connected && stopReason.get() == null && outbox.offer(request);
    }

    private void readUpdates() {
        try {
            if (stopReason.get() != null) {
                return;
            }
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MILLIS);
            socket.setTcpNoDelay(true);
            LineChannel channel = new LineChannel(socket);
            connected = true;
            sender = Thread.ofVirtual().name("race-client-sender").unstarted(() -> sendRequests(channel));
            sender.start();

            while (stopReason.get() == null) {
                String line = channel.read();
                if (line == null) {
                    stopReason.compareAndSet(null, "Disconnected: the server closed the connection.");
                    break;
                }
                Message decoded;
                try {
                    decoded = Protocol.decodeMessage(line);
                } catch (IllegalArgumentException badMessage) {
                    stopReason.compareAndSet(null, "Disconnected: the server sent an invalid message.");
                    break;
                }
                listener.onMessage(decoded);
            }
        } catch (IOException failed) {
            stopReason.compareAndSet(null, connected
                    ? "Disconnected: lost connection to the server."
                    : "Could not connect to " + host + ":" + port + ".");
        } finally {
            connected = false;
            stopReason.compareAndSet(null, "Disconnected.");
            closeTransport();
            listener.onClosed(stopReason.get());
        }
    }

    private void sendRequests(LineChannel channel) {
        try {
            while (stopReason.get() == null) {
                Request request = outbox.take();
                channel.write(Protocol.encodeRequest(request));
                if (request instanceof Protocol.Disconnect) {
                    return; // QUIT asks the server to close the connection.
                }
            }
        } catch (IOException failed) {
            if (stopReason.compareAndSet(null, "Disconnected: could not send a request to the server.")) {
                closeTransport();
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    /** Cancels the connection without waiting on network work on the caller's thread. */
    @Override
    public void close() {
        if (stopReason.compareAndSet(null, "Disconnected.")) {
            Thread.startVirtualThread(this::closeTransport);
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
        }
    }
}

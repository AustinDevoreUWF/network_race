package cop4027.horserace.server;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// Used AI for small error fixes and comments

/** Owns the listening socket and the lifecycle of independent TCP sessions. */
final class RaceServer implements AutoCloseable {
    private final ServerSocket listener;
    private final RaceGame game;
    private final Set<ClientSession> sessions = new HashSet<>();
    private volatile boolean closed;

    RaceServer(int port, Duration countdown) throws IOException {
        listener = new ServerSocket(port);
        game = new RaceGame(countdown);
    }

    int port() {
        return listener.getLocalPort();
    }

    void serve() throws IOException {
        while (!closed) {
            try {
                openSession(listener.accept());
            } catch (SocketException stopped) {
                if (!closed) {
                    throw stopped;
                }
            }
        }
    }

    private void openSession(Socket socket) throws IOException {
        synchronized (this) {
            if (!closed) {
                ClientSession session = new ClientSession(socket, game, this::removeSession);
                sessions.add(session);
                session.start();
                return;
            }
        }
        socket.close();
    }

    private synchronized void removeSession(ClientSession session) {
        sessions.remove(session);
    }

    @Override
    public void close() {
        List<ClientSession> active;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            active = List.copyOf(sessions);
        }

        try {
            listener.close();
        } catch (IOException ignored) {
            // Shutdown still proceeds for every session.
        } finally {
            game.close();
            active.forEach(ClientSession::close);
        }
    }
}

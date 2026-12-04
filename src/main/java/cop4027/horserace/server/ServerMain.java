package cop4027.horserace.server;

import cop4027.horserace.shared.Protocol;
import java.io.IOException;

public final class ServerMain {
    private ServerMain() {}

    public static void main(String[] args) {
        int port;
        try {
            port = readPort(args);
        } catch (IllegalArgumentException invalidPort) {
            System.err.println("Pass one optional server port from 1 through 65535.");
            return;
        }

        try (RaceServer server = new RaceServer(port, RaceGame.STANDARD_COUNTDOWN)) {
            Runtime.getRuntime().addShutdownHook(new Thread(server::close, "close-race-server"));
            System.out.println("Horse race server listening on TCP port " + server.port() + ".");
            server.serve();
        } catch (IOException failed) {
            System.err.println("Horse race server on TCP port " + port + " stopped: " + failed.getMessage());
        }
    }

    private static int readPort(String[] args) {
        if (args.length == 0) {
            return Protocol.DEFAULT_PORT;
        }
        if (args.length != 1) {
            throw new IllegalArgumentException();
        }
        int port = Integer.parseInt(args[0]);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException();
        }
        return port;
    }
}

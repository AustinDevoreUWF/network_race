package cop4027.horserace.server;

import cop4027.horserace.client.ClientRaceState;
import cop4027.horserace.client.RaceConnection;
import cop4027.horserace.shared.LineChannel;
import cop4027.horserace.shared.Protocol;
import cop4027.horserace.shared.Protocol.Feedback;
import cop4027.horserace.shared.Protocol.Identity;
import cop4027.horserace.shared.Protocol.Message;
import cop4027.horserace.shared.Protocol.Phase;
import cop4027.horserace.shared.Protocol.Snapshot;
import java.io.IOException;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

// Used AI to write this test file

/** Repeatable backend checks. Run as a Java Application with JDK 21. */
public final class RaceVerification {
    private RaceVerification() {}

    public static void main(String[] args) throws Exception {
        CountDownLatch countdownStarted = new CountDownLatch(1);
        try (var scenarios = Executors.newVirtualThreadPerTaskExecutor()) {
            var standardTimer = scenarios.submit(() -> {
                standardCountdown(countdownStarted);
                return null;
            });
            require(countdownStarted.await(4, TimeUnit.SECONDS), "Default timer scenario did not start.");

            sevenClientsAndValidation();
            System.out.println("PASS: seven clients, exclusive selection, switching, disconnect, and validation");
            realRaceAndLateJoins();
            System.out.println("PASS: concurrent starts and resets, six moving horses, late joins, and idle updates");
            finishAndRoundIsolation();
            System.out.println("PASS: competing finishes, disconnected winner, repeated rounds, and stale work");
            cancelledCountdown();
            manualVersusTimer();
            System.out.println("PASS: countdown cancellation and restart, timed/manual start, and selection/start");
            clientTransport();
            clientUpdateOrdering();
            System.out.println("PASS: background client connection, unavailable server, shutdown, and stale UI updates");

            standardTimer.get(27, TimeUnit.SECONDS);
            System.out.println("PASS: real 20-second countdown, later arrival, automatic spectator-only start");
        }
    }

    private static void sevenClientsAndValidation() throws Exception {
        try (Fixture fixture = new Fixture(RaceGame.STANDARD_COUNTDOWN)) {
            List<Peer> peers = new ArrayList<>();
            for (int index = 0; index < 7; index++) {
                peers.add(fixture.join());
            }
            Peer first = peers.get(0);
            Peer second = peers.get(1);
            Peer spectator = peers.get(6);
            require(first.latest.phase() == Phase.WAITING && first.latest.countdownSeconds() == 20,
                    "First client should see a waiting round with 20 seconds.");
            require(empty(spectator.latest), "A new race should have zero positions and no selections.");
            require(peers.stream().map(peer -> peer.id).distinct().count() == 7, "Client IDs must be unique.");

            List<Feedback> selections = compete(() -> first.request("SELECT|1|1"),
                    () -> second.request("SELECT|1|1"));
            require(selections.stream().filter(Feedback::success).count() == 1, "Two clients won one horse.");
            Peer owner = selections.get(0).success() ? first : second;
            Peer other = owner == first ? second : first;
            require(other.request("SELECT|1|2").success(), "Second horse should be available.");
            for (int index = 2; index < 6; index++) {
                require(peers.get(index).request("SELECT|1|" + (index + 1)).success(),
                        "A free horse was rejected.");
            }

            Snapshot full = spectator.state(state -> state.horses().stream().allMatch(horse -> horse.owner() > 0));
            require(full.selectedHorse(spectator.id) == 0, "The seventh client must be a spectator.");
            for (Peer peer : peers) {
                require(peer.state(state -> state.horses().equals(full.horses())).horses().equals(full.horses()),
                        "A client missed the ownership broadcast.");
            }
            require(!spectator.request("SELECT|1|6").success(), "A spectator took an occupied horse.");
            require(!other.request("SELECT|1|1").success() && other.latest.selectedHorse(other.id) == 2,
                    "A rejected switch lost the previous selection.");
            require(owner.request("SELECT|1|1").success() && owner.latest.selectedHorse(owner.id) == 1,
                    "Reselecting an owned horse must preserve ownership.");
            require(owner.request("WATCH|1").success(), "Watch Only should release a waiting selection.");
            require(other.request("SELECT|1|1").success() && other.latest.horses().get(1).owner() == 0,
                    "Switching did not release the previous horse.");
            other.send("QUIT");
            spectator.state(state -> state.horses().getFirst().owner() == 0);
            Peer returning = fixture.join();
            require(returning.id > spectator.id, "A reconnect reused an ID.");
            require(returning.request("SELECT|1|1").success(), "Waiting QUIT did not release the horse.");

            List<String> invalid = List.of("", "SPAWN", "SELECT|1", "SELECT|1|7", "START|-1",
                    "START|999999999999999999999", "WATCH|abc", "NEW|1", "WATCH|2",
                    "START|1|extra", "QUIT|1", "A".repeat(1200));
            for (String command : invalid) {
                Feedback rejection = returning.request(command);
                require(!rejection.success() && !rejection.text().isBlank(), "Accepted invalid request: " + command);
            }
            require(returning.latest.selectedHorse(returning.id) == 1,
                    "A malformed or out-of-phase request changed the selection.");
            require(returning.request("WATCH|1").success(), "Errors prevented later valid requests.");
        }
    }

    private static void realRaceAndLateJoins() throws Exception {
        try (Fixture fixture = new Fixture(RaceGame.STANDARD_COUNTDOWN)) {
            Peer first = fixture.join();
            Peer second = fixture.join();
            List<Feedback> starts = compete(() -> first.request("START|1"), () -> second.request("START|1"));
            require(starts.stream().filter(Feedback::success).count() == 1, "Exactly one Start must succeed.");
            require(!first.request("SELECT|1|1").success() && !first.request("WATCH|1").success(),
                    "Selections were editable during the race.");

            Snapshot moving = first.state(state -> state.phase() == Phase.RUNNING
                    && state.horses().stream().allMatch(horse -> horse.position() > 0));
            Peer arrivingDuringRace = fixture.join();
            require(arrivingDuringRace.latest.phase() == Phase.RUNNING
                    && (arrivingDuringRace.latest.equals(moving) || arrivingDuringRace.latest.isNewerThan(moving)),
                    "The late-running snapshot is stale or missing.");
            require(arrivingDuringRace.latest.countdownSeconds() == -1, "Running snapshots cannot have countdowns.");

            Snapshot finalState = first.state(state -> state.phase() == Phase.FINISHED);
            require(finalState.result().owner() == 0 && finalState.result().elapsedSeconds() > 0,
                    "The unselected winner or server elapsed time was wrong.");
            require(finalState.horses().stream().filter(horse -> horse.position() == Protocol.FINISH_POSITION)
                    .count() == 1, "Exactly one racing horse should reach the finish line.");
            require(finalState.equals(second.state(state -> state.phase() == Phase.FINISHED)),
                    "Idle peer received a different result.");
            require(finalState.equals(arrivingDuringRace.state(state -> state.phase() == Phase.FINISHED)),
                    "Running late joiner received a different result.");
            Peer arrivingAfterRace = fixture.join();
            require(arrivingAfterRace.latest.equals(finalState), "A finished late joiner missed the result.");

            List<Feedback> resets = compete(() -> first.request("NEW|1"), () -> second.request("NEW|1"));
            require(resets.stream().filter(Feedback::success).count() == 1, "Exactly one New Race must succeed.");
            for (Peer peer : List.of(first, second, arrivingDuringRace, arrivingAfterRace)) {
                Snapshot next = peer.state(state -> state.round() > 1);
                require(next.round() == 2 && next.phase() == Phase.WAITING && empty(next)
                        && next.countdownSeconds() == 20, "New Race did not reset state on the original TCP socket.");
            }
            require(!arrivingAfterRace.request("SELECT|1|2").success(), "An earlier round changed the current game.");
            require(arrivingAfterRace.request("SELECT|2|2").success(), "The new round is not playable.");
        }
    }

    private static void finishAndRoundIsolation() throws Exception {
        try (RaceGame game = new RaceGame(RaceGame.STANDARD_COUNTDOWN)) {
            GamePeer first = new GamePeer(game);
            GamePeer second = new GamePeer(game);
            game.handle(first.id, new Protocol.Select(1, 1));
            game.handle(second.id, new Protocol.Select(1, 2));
            game.handle(first.id, new Protocol.Start(1));
            game.leave(first.id);
            game.leave(second.id);

            compete(() -> game.advance(1, 0, 100), () -> game.advance(1, 1, 100));
            GamePeer late = new GamePeer(game);
            Snapshot finalState = late.latest();
            long expectedOwner = finalState.result().horse() == 1 ? first.id : second.id;
            require(finalState.phase() == Phase.FINISHED && finalState.result().owner() == expectedOwner,
                    "Everyone leaving during a race discarded the finished result or frozen winner.");
            require(finalState.horses().stream().filter(horse -> horse.position() == 100).count() == 1,
                    "Competing finish commits produced more than one winner.");
            require(!game.advance(1, 2, 100) && late.latest().equals(finalState),
                    "Positions changed after the finish.");

            for (long round = 2; round <= 5; round++) {
                game.handle(late.id, new Protocol.NewRace(round - 1));
                require(late.latest().round() == round && empty(late.latest()), "Repeated New Race leaked state.");
                game.handle(late.id, new Protocol.Start(round));
                require(!game.advance(round - 1, 0, 100), "An old worker moved a horse in a new race.");
                game.advance(round, 2, 100);
                require(late.latest().phase() == Phase.FINISHED && late.latest().result().owner() == 0,
                        "An unselected result retained an owner from an earlier round.");
            }
        }
    }

    private static void cancelledCountdown() throws Exception {
        try (RaceGame game = new RaceGame(Duration.ofMillis(1500))) {
            GamePeer leaving = new GamePeer(game);
            Thread.sleep(800);
            game.leave(leaving.id);
            GamePeer fresh = new GamePeer(game);
            require(fresh.latest().countdownSeconds() == 2, "Rejoining did not start a fresh countdown.");
            Thread.sleep(900);
            require(fresh.latest().phase() == Phase.WAITING, "The cancelled countdown started the restarted timer.");
            fresh.state(state -> state.phase() == Phase.RUNNING, 2);
        }
    }

    private static void manualVersusTimer() throws Exception {
        for (long wait : List.of(175L, 200L, 225L)) {
            try (RaceGame game = new RaceGame(Duration.ofMillis(200))) {
                GamePeer spectator = new GamePeer(game);
                GamePeer selector = new GamePeer(game);
                Thread.sleep(wait);
                compete(() -> {
                    game.handle(spectator.id, new Protocol.Start(1));
                    return null;
                }, () -> {
                    game.handle(selector.id, new Protocol.Select(1, 4));
                    return null;
                });
                selector.state(state -> state.phase() == Phase.RUNNING, 2);
                require((selector.latest().horses().get(3).owner() == selector.id) == selector.lastReply().success(),
                        "A competing selection was not consistent with the atomic start.");
                long runningStarts = spectator.events.stream().filter(message -> message instanceof Snapshot state
                        && state.phase() == Phase.RUNNING
                        && state.horses().stream().allMatch(horse -> horse.position() == 0)).count();
                require(runningStarts == 1, "Manual Start and countdown expiration caused two starts.");
            }
        }
    }

    private static void standardCountdown(CountDownLatch started) throws Exception {
        try (Fixture fixture = new Fixture(RaceGame.STANDARD_COUNTDOWN)) {
            long begin = System.nanoTime();
            Peer first = fixture.join();
            require(first.latest.countdownSeconds() == 20, "Standard countdown must start at 20.");
            started.countDown();
            first.state(state -> state.phase() == Phase.WAITING && state.countdownSeconds() <= 19);
            Peer later = fixture.join();
            require(later.latest.countdownSeconds() <= 19, "Later join restarted the countdown.");
            require(first.request("SELECT|1|5").success(), "Could not test a selection during the countdown.");
            require(first.request("WATCH|1").success(), "Could not restore a spectator-only race.");
            Snapshot running = later.state(state -> state.phase() == Phase.RUNNING);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
            require(elapsed >= 19_500 && elapsed < 22_000, "Automatic start was not near 20 seconds.");
            require(running.horses().stream().allMatch(horse -> horse.owner() == 0),
                    "Spectator-only automatic start unexpectedly had a selection.");
        }
    }

    private static void clientTransport() throws Exception {
        int port;
        try (Fixture fixture = new Fixture(RaceGame.STANDARD_COUNTDOWN)) {
            port = fixture.server.port();
            ClientEvents listener = new ClientEvents();
            try (RaceConnection connection = new RaceConnection(Protocol.DEFAULT_HOST, port, listener)) {
                connection.start();
                long id = ((Identity) listener.next()).clientId();
                Snapshot initial = (Snapshot) listener.next();
                require(connection.send(new Protocol.Select(initial.round(), 3)), "Client did not queue Select.");
                Snapshot selected = (Snapshot) listener.next();
                require(selected.selectedHorse(id) == 3 && ((Feedback) listener.next()).success(),
                        "Client transport did not deliver state followed by feedback.");

                ClientEvents closingEvents = new ClientEvents();
                RaceConnection closing = new RaceConnection(Protocol.DEFAULT_HOST, port, closingEvents);
                closing.start();
                closing.close();
                require(closingEvents.closed().startsWith("Disconnected"), "The connection did not cancel.");
                fixture.server.close();
                require(listener.closed().startsWith("Disconnected"), "Client missed server shutdown.");
                require(!connection.send(new Protocol.Start(1)), "Client still allowed sends after disconnect.");
            }
        }

        ClientEvents listener = new ClientEvents();
        try (RaceConnection connection = new RaceConnection(Protocol.DEFAULT_HOST, port, listener)) {
            connection.start();
            require(listener.closed().startsWith("Could not connect"), "Unavailable server had no usable status.");
        }
    }

    private static void clientUpdateOrdering() throws Exception {
        try (RaceGame game = new RaceGame(RaceGame.STANDARD_COUNTDOWN)) {
            GamePeer peer = new GamePeer(game);
            Snapshot before = peer.latest();
            game.handle(peer.id, new Protocol.Select(1, 1));
            Snapshot after = peer.latest();
            ClientRaceState displayed = new ClientRaceState();
            require(displayed.accept(after) && !displayed.accept(before) && !displayed.accept(after),
                    "The UI model accepted a stale or duplicate revision.");
            game.handle(peer.id, new Protocol.Start(1));
            game.advance(1, 0, 100);
            Snapshot finished = peer.latest();
            game.handle(peer.id, new Protocol.NewRace(1));
            require(displayed.accept(peer.latest()) && !displayed.accept(finished),
                    "The UI model compared revisions before comparing rounds.");
        }
    }

    private static boolean empty(Snapshot state) {
        return state.result() == null
                && state.horses().stream().allMatch(horse -> horse.position() == 0 && horse.owner() == 0);
    }

    private static <T> List<T> compete(Callable<T> first, Callable<T> second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var firstResult = threads.submit(() -> afterSignal(ready, go, first));
            var secondResult = threads.submit(() -> afterSignal(ready, go, second));
            boolean bothReady = ready.await(2, TimeUnit.SECONDS);
            go.countDown();
            require(bothReady, "Concurrent actions never became ready.");
            return java.util.Arrays.asList(firstResult.get(27, TimeUnit.SECONDS),
                    secondResult.get(27, TimeUnit.SECONDS));
        }
    }

    private static <T> T afterSignal(CountDownLatch ready, CountDownLatch go, Callable<T> operation)
            throws Exception {
        ready.countDown();
        go.await();
        return operation.call();
    }

    private static void require(boolean success, String message) {
        if (!success) {
            throw new AssertionError(message);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final RaceServer server;
        private final Thread acceptor;
        private final List<Peer> peers = new ArrayList<>();
        private final AtomicReference<IOException> serverError = new AtomicReference<>();

        Fixture(Duration countdown) throws IOException {
            server = new RaceServer(0, countdown);
            acceptor = Thread.startVirtualThread(() -> {
                try {
                    server.serve();
                } catch (IOException failure) {
                    serverError.set(failure);
                }
            });
        }

        Peer join() throws IOException {
            Peer peer = new Peer(server.port());
            peers.add(peer);
            return peer;
        }

        @Override
        public void close() throws IOException {
            for (Peer peer : peers) {
                peer.socket.close();
            }
            server.close();
            try {
                require(acceptor.join(Duration.ofSeconds(3)), "TCP server did not stop.");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted during server cleanup.", stopped);
            }
            require(serverError.get() == null, "Server stopped unexpectedly: " + serverError.get());
        }
    }

    private static final class Peer {
        private final Socket socket;
        private final LineChannel channel;
        private final long id;
        private Snapshot latest;

        Peer(int port) throws IOException {
            socket = new Socket(Protocol.DEFAULT_HOST, port);
            socket.setSoTimeout(25_000);
            channel = new LineChannel(socket);
            id = ((Identity) next()).clientId();
            require(next() instanceof Snapshot, "Expected a snapshot immediately after identity.");
        }

        void send(String line) throws IOException {
            channel.write(line);
        }

        Feedback request(String line) throws IOException {
            send(line);
            while (true) {
                if (next() instanceof Feedback feedback) {
                    return feedback;
                }
            }
        }

        Snapshot state(Predicate<Snapshot> condition) throws IOException {
            while (!condition.test(latest)) {
                next();
            }
            return latest;
        }

        private Message next() throws IOException {
            String line = channel.read();
            require(line != null, "Peer disconnected before the expected message.");
            Message message = Protocol.decodeMessage(line);
            if (message instanceof Snapshot snapshot) {
                require(snapshot.isNewerThan(latest), "Snapshots on one socket were out of order.");
                latest = snapshot;
            }
            return message;
        }
    }

    private static final class GamePeer {
        private final BlockingQueue<Message> events = new LinkedBlockingQueue<>();
        private final AtomicReference<Snapshot> snapshot = new AtomicReference<>();
        private final AtomicReference<Feedback> reply = new AtomicReference<>();
        private final long id;

        GamePeer(RaceGame game) {
            id = game.join(message -> {
                if (message instanceof Snapshot state) {
                    snapshot.set(state);
                } else if (message instanceof Feedback feedback) {
                    reply.set(feedback);
                }
                events.add(message);
            });
        }

        Snapshot latest() {
            return snapshot.get();
        }

        Feedback lastReply() {
            return reply.get();
        }

        Snapshot state(Predicate<Snapshot> condition, long maxSeconds) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(maxSeconds);
            while (!condition.test(latest())) {
                long remaining = deadline - System.nanoTime();
                require(remaining > 0 && events.poll(remaining, TimeUnit.NANOSECONDS) != null,
                        "Expected game state never arrived.");
            }
            return latest();
        }
    }

    private static final class ClientEvents implements RaceConnection.Listener {
        private final BlockingQueue<Message> messages = new LinkedBlockingQueue<>();
        private final BlockingQueue<String> status = new LinkedBlockingQueue<>();

        @Override
        public void onMessage(Message message) {
            messages.add(message);
        }

        @Override
        public void onClosed(String reason) {
            status.add(reason);
        }

        Message next() throws InterruptedException {
            Message message = messages.poll(5, TimeUnit.SECONDS);
            require(message != null, "The client received no message.");
            return message;
        }

        String closed() throws InterruptedException {
            String reason = status.poll(6, TimeUnit.SECONDS);
            require(reason != null, "The client did not report disconnect.");
            return reason;
        }
    }
}

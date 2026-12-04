package cop4027.horserace.server;

import cop4027.horserace.shared.Protocol;
import cop4027.horserace.shared.Protocol.Feedback;
import cop4027.horserace.shared.Protocol.Horse;
import cop4027.horserace.shared.Protocol.Identity;
import cop4027.horserace.shared.Protocol.Message;
import cop4027.horserace.shared.Protocol.Phase;
import cop4027.horserace.shared.Protocol.Result;
import cop4027.horserace.shared.Protocol.RoundRequest;
import cop4027.horserace.shared.Protocol.Select;
import cop4027.horserace.shared.Protocol.Snapshot;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static cop4027.horserace.shared.Protocol.FINISH_POSITION;
import static cop4027.horserace.shared.Protocol.HORSE_COUNT;

// Used AI for small error fixes and comments

/** Owns race state and serializes transitions and publication on its monitor. */
final class RaceGame implements AutoCloseable {
    static final Duration STANDARD_COUNTDOWN = Duration.ofSeconds(20);
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private final Map<Long, Consumer<Message>> clients = new LinkedHashMap<>();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(
            1, Thread.ofVirtual().name("race-countdown").factory());
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final long countdownNanos;
    private final int[] positions = new int[HORSE_COUNT];
    private final long[] owners = new long[HORSE_COUNT];

    private long nextClientId = 1;
    private long round = 1;
    private long revision;
    private Phase phase = Phase.WAITING;
    private Countdown countdown;
    private ScheduledFuture<?> nextTick;
    private int countdownSeconds = -1;
    private long startedAt;
    private Result result;
    private boolean closed;

    RaceGame(Duration countdownDuration) {
        this.countdownNanos = countdownDuration.toNanos();
        timer.setRemoveOnCancelPolicy(true);
    }

    /** Outboxes must enqueue without waiting for capacity and must never perform socket I/O. */
    synchronized long join(Consumer<Message> outbox) {
        if (closed) {
            throw new IllegalStateException("The server is closing.");
        }
        long clientId = nextClientId++;
        clients.put(clientId, outbox);
        outbox.accept(new Identity(clientId));
        if (phase == Phase.WAITING && countdown == null) {
            beginCountdown();
            publishChange();
        } else {
            outbox.accept(snapshot());
        }
        return clientId;
    }

    synchronized void leave(long clientId) {
        if (clients.remove(clientId) == null || phase != Phase.WAITING) {
            return;
        }
        boolean changed = release(clientId);
        if (clients.isEmpty()) {
            cancelCountdown();
            changed = true;
        }
        if (changed) {
            publishChange();
        }
    }

    synchronized void handle(long clientId, RoundRequest request) {
        if (!clients.containsKey(clientId)) {
            return;
        }
        if (request.round() != round) {
            reply(clientId, false, "That request is for an old or unknown round. Current round is " + round + ".");
            return;
        }

        switch (request) {
            case Select select -> select(clientId, select.horse());
            case Protocol.Watch ignored -> watch(clientId);
            case Protocol.Start ignored -> {
                boolean started = startRace(round);
                reply(clientId, started, started ? "Race started." : "Start is available only while waiting.");
            }
            case Protocol.NewRace ignored -> newRace(clientId);
        }
    }

    synchronized void reject(long clientId, String error) {
        reply(clientId, false, error);
    }

    private void select(long clientId, int horse) {
        if (phase != Phase.WAITING) {
            reply(clientId, false, "Selections are open only while waiting.");
            return;
        }
        if (horse < 1 || horse > HORSE_COUNT) {
            reply(clientId, false, "Horse number must be 1 through 6.");
            return;
        }
        int index = horse - 1;
        if (owners[index] == clientId) {
            reply(clientId, true, "You already selected Horse " + horse + ".");
        } else if (owners[index] != 0) {
            reply(clientId, false, "Horse " + horse + " is unavailable.");
        } else {
            release(clientId);
            owners[index] = clientId;
            publishChange();
            reply(clientId, true, "You selected Horse " + horse + ".");
        }
    }

    private void watch(long clientId) {
        if (phase != Phase.WAITING) {
            reply(clientId, false, "Watch Only is available only while waiting.");
            return;
        }
        if (release(clientId)) {
            publishChange();
        }
        reply(clientId, true, "You are watching as a spectator.");
    }

    private boolean release(long clientId) {
        for (int index = 0; index < owners.length; index++) {
            if (owners[index] == clientId) {
                owners[index] = 0;
                return true;
            }
        }
        return false;
    }

    private void beginCountdown() {
        Countdown period = new Countdown(round, System.nanoTime() + countdownNanos);
        countdown = period;
        countdownSeconds = secondsRemaining(countdownNanos);
        scheduleNextTick(period);
    }

    private static int secondsRemaining(long nanosRemaining) {
        return (int) Math.ceil((double) nanosRemaining / SECOND);
    }

    private void scheduleNextTick(Countdown period) {
        long nextBoundary = period.deadlineNanos() - (countdownSeconds - 1L) * SECOND;
        long delay = Math.max(0, nextBoundary - System.nanoTime());
        nextTick = timer.schedule(() -> tick(period), delay, TimeUnit.NANOSECONDS);
    }

    private synchronized void tick(Countdown period) {
        // The token also distinguishes cancelled and restarted countdowns within the same round.
        if (period != countdown || period.round() != round || phase != Phase.WAITING) {
            return;
        }
        long remaining = period.deadlineNanos() - System.nanoTime();
        if (remaining <= 0) {
            startRace(period.round());
            return;
        }
        int seconds = secondsRemaining(remaining);
        if (seconds != countdownSeconds) {
            countdownSeconds = seconds;
            publishChange();
        }
        scheduleNextTick(period);
    }

    private void cancelCountdown() {
        countdown = null;
        countdownSeconds = -1;
        if (nextTick != null) {
            nextTick.cancel(false);
            nextTick = null;
        }
    }

    /** Both the request handler and timer call this while holding the game monitor. */
    private boolean startRace(long expectedRound) {
        if (closed || expectedRound != round || phase != Phase.WAITING || clients.isEmpty()) {
            return false;
        }
        phase = Phase.RUNNING;
        startedAt = System.nanoTime();
        cancelCountdown();
        publishChange();
        for (int index = 0; index < HORSE_COUNT; index++) {
            int horseIndex = index;
            workers.execute(() -> runHorse(expectedRound, horseIndex));
        }
        return true;
    }

    private void runHorse(long workerRound, int horseIndex) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        try {
            do {
                Thread.sleep(random.nextInt(100, 201));
            } while (advance(workerRound, horseIndex, random.nextInt(1, 4)));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    /** False tells the worker that its race ended or was replaced. */
    synchronized boolean advance(long workerRound, int horseIndex, int distance) {
        if (closed || workerRound != round || phase != Phase.RUNNING) {
            return false;
        }
        positions[horseIndex] = Math.min(FINISH_POSITION, positions[horseIndex] + distance);
        if (positions[horseIndex] == FINISH_POSITION) {
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            result = new Result(horseIndex + 1, owners[horseIndex], elapsedMillis);
            phase = Phase.FINISHED;
        }
        publishChange();
        return phase == Phase.RUNNING;
    }

    private void newRace(long clientId) {
        if (phase != Phase.FINISHED) {
            reply(clientId, false, "New Race is available after a race finishes.");
            return;
        }
        round++;
        revision = 0;
        phase = Phase.WAITING;
        Arrays.fill(positions, 0);
        Arrays.fill(owners, 0);
        result = null;
        startedAt = 0;
        beginCountdown();
        publishChange();
        reply(clientId, true, "New race created.");
    }

    private Snapshot snapshot() {
        List<Horse> horses = new ArrayList<>(HORSE_COUNT);
        for (int index = 0; index < HORSE_COUNT; index++) {
            horses.add(new Horse(positions[index], owners[index]));
        }
        return new Snapshot(round, revision, phase, countdownSeconds, horses, result);
    }

    private void publishChange() {
        revision++;
        Snapshot state = snapshot();
        clients.values().forEach(outbox -> outbox.accept(state));
    }

    private void reply(long clientId, boolean success, String text) {
        Consumer<Message> outbox = clients.get(clientId);
        if (outbox != null) {
            outbox.accept(new Feedback(success, text));
        }
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            cancelCountdown();
            clients.clear();
            timer.shutdownNow();
            workers.shutdownNow();
        }
    }

    private record Countdown(long round, long deadlineNanos) {}
}

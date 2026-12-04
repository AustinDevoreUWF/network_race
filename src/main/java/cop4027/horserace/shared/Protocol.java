package cop4027.horserace.shared;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

public final class Protocol {
    public static final String DEFAULT_HOST = "localhost";
    public static final int DEFAULT_PORT = 5050;
    public static final int HORSE_COUNT = 6;
    public static final int FINISH_POSITION = 100;

    public enum Phase { WAITING, RUNNING, FINISHED }

    public sealed interface Request permits RoundRequest, Disconnect {}

    public sealed interface RoundRequest extends Request permits Select, Watch, Start, NewRace {
        long round();
    }

    public record Select(long round, int horse) implements RoundRequest {}
    public record Watch(long round) implements RoundRequest {}
    public record Start(long round) implements RoundRequest {}
    public record NewRace(long round) implements RoundRequest {}
    public record Disconnect() implements Request {}

    public sealed interface Message permits Identity, Snapshot, Feedback {}

    public record Identity(long clientId) implements Message {}

    /** Owner zero means this horse is available. */
    public record Horse(int position, long owner) {}

    /** Owner zero means no client won. */
    public record Result(int horse, long owner, long elapsedMillis) {
        public double elapsedSeconds() {
            return elapsedMillis / 1000.0;
        }

        public String outcomeText() {
            if (owner == 0) {
                return "No client wins because nobody selected Horse " + horse + ".";
            }
            return clientName(owner) + " wins because they selected Horse " + horse + ".";
        }

        public String timeText() {
            return String.format(Locale.ROOT, "Race time: %.2f seconds", elapsedSeconds());
        }
    }

    /** Countdown -1 means inactive. Horses are ordered by horse number, one through six. */
    public record Snapshot(long round, long revision, Phase phase, int countdownSeconds,
                           List<Horse> horses, Result result) implements Message {
        public Snapshot {
            Objects.requireNonNull(phase);
            horses = List.copyOf(horses);
            if (horses.size() != HORSE_COUNT) {
                throw new IllegalArgumentException("A snapshot needs six horses.");
            }
        }

        public int selectedHorse(long clientId) {
            if (clientId > 0) {
                for (int index = 0; index < horses.size(); index++) {
                    if (horses.get(index).owner() == clientId) {
                        return index + 1;
                    }
                }
            }
            return 0;
        }

        public boolean isNewerThan(Snapshot previous) {
            return previous == null || round > previous.round
                    || (round == previous.round && revision > previous.revision);
        }
    }

    public record Feedback(boolean success, String text) implements Message {}

    private Protocol() {}

    public static String clientName(long clientId) {
        return "Client " + clientId;
    }

    public static String encodeRequest(Request request) {
        return switch (request) {
            case Select select -> "SELECT|" + select.round() + "|" + select.horse();
            case Watch watch -> "WATCH|" + watch.round();
            case Start start -> "START|" + start.round();
            case NewRace next -> "NEW|" + next.round();
            case Disconnect ignored -> "QUIT";
        };
    }

    public static Request decodeRequest(String line) {
        String[] fields = line.split("\\|", -1);
        return switch (fields[0]) {
            case "SELECT" -> {
                requireCount(fields, 3, "Use SELECT|round|horse.");
                long round = number(fields[1], 1, Long.MAX_VALUE, "Round ID must be a positive integer.");
                int horse = (int) number(fields[2], 1, HORSE_COUNT, "Horse number must be 1 through 6.");
                yield new Select(round, horse);
            }
            case "WATCH", "START", "NEW" -> {
                requireCount(fields, 2, "Use " + fields[0] + "|round.");
                long round = number(fields[1], 1, Long.MAX_VALUE, "Round ID must be a positive integer.");
                yield switch (fields[0]) {
                    case "WATCH" -> new Watch(round);
                    case "START" -> new Start(round);
                    default -> new NewRace(round);
                };
            }
            case "QUIT" -> {
                requireCount(fields, 1, "Use QUIT without any fields.");
                yield new Disconnect();
            }
            default -> throw new IllegalArgumentException("Unknown command. Use SELECT, WATCH, START, NEW, or QUIT.");
        };
    }

    public static String encodeMessage(Message message) {
        return switch (message) {
            case Identity identity -> "ID|" + identity.clientId();
            case Feedback feedback -> (feedback.success() ? "OK|" : "ERR|") + feedback.text();
            case Snapshot state -> {
                StringBuilder line = new StringBuilder("STATE|")
                        .append(state.round()).append('|').append(state.revision()).append('|')
                        .append(state.phase()).append('|').append(state.countdownSeconds());
                for (Horse horse : state.horses()) {
                    line.append('|').append(horse.position()).append('|').append(horse.owner());
                }
                if (state.result() != null) {
                    line.append('|').append(state.result().horse()).append('|')
                            .append(state.result().owner()).append('|').append(state.result().elapsedMillis());
                }
                yield line.toString();
            }
        };
    }

    public static Message decodeMessage(String line) {
        if (line.startsWith("OK|")) {
            return new Feedback(true, line.substring(3));
        }
        if (line.startsWith("ERR|")) {
            return new Feedback(false, line.substring(4));
        }
        String[] fields = line.split("\\|", -1);
        return switch (fields[0]) {
            case "ID" -> {
                requireCount(fields, 2, "Malformed identity.");
                yield new Identity(wireNumber(fields[1], 1, Long.MAX_VALUE));
            }
            case "STATE" -> decodeSnapshot(fields);
            default -> throw new IllegalArgumentException("Unknown server message.");
        };
    }

    private static Snapshot decodeSnapshot(String[] fields) {
        int withoutResult = 5 + HORSE_COUNT * 2;
        if (fields.length != withoutResult && fields.length != withoutResult + 3) {
            throw new IllegalArgumentException("Malformed state message.");
        }
        long round = wireNumber(fields[1], 1, Long.MAX_VALUE);
        long revision = wireNumber(fields[2], 0, Long.MAX_VALUE);
        Phase phase = Phase.valueOf(fields[3]);
        int countdown = fields[4].equals("-1") ? -1 : (int) wireNumber(fields[4], 1, Integer.MAX_VALUE);
        if ((phase == Phase.FINISHED) != (fields.length == withoutResult + 3)
                || (phase != Phase.WAITING && countdown >= 0)) {
            throw new IllegalArgumentException("State fields do not match the race phase.");
        }
        List<Horse> horses = new ArrayList<>(HORSE_COUNT);
        for (int index = 5; index < withoutResult; index += 2) {
            int position = (int) wireNumber(fields[index], 0, FINISH_POSITION);
            long owner = wireNumber(fields[index + 1], 0, Long.MAX_VALUE);
            horses.add(new Horse(position, owner));
        }
        Result result = null;
        if (phase == Phase.FINISHED) {
            result = new Result((int) wireNumber(fields[withoutResult], 1, HORSE_COUNT),
                    wireNumber(fields[withoutResult + 1], 0, Long.MAX_VALUE),
                    wireNumber(fields[withoutResult + 2], 0, Long.MAX_VALUE));
        }
        return new Snapshot(round, revision, phase, countdown, horses, result);
    }

    private static long wireNumber(String text, long min, long max) {
        return number(text, min, max, "Malformed state or identity number.");
    }

    private static long number(String text, long min, long max, String error) {
        if (text.isEmpty() || !text.chars().allMatch(character -> character >= '0' && character <= '9')) {
            throw new IllegalArgumentException(error);
        }
        try {
            long value = Long.parseLong(text);
            if (value >= min && value <= max) {
                return value;
            }
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException(error);
        }
        throw new IllegalArgumentException(error);
    }

    private static void requireCount(String[] fields, int required, String error) {
        if (fields.length != required) {
            throw new IllegalArgumentException(error);
        }
    }
}

package cop4027.horserace.shared;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** One reader and one writer may use a connection concurrently. */
public final class LineChannel {
    private static final int MAX_LINE_CHARS = 1024;
    private final BufferedReader reader;
    private final BufferedWriter writer;

    public LineChannel(Socket socket) throws IOException {
        reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
    }

    public String read() throws IOException {
        StringBuilder line = new StringBuilder();
        boolean tooLong = false;
        for (int character; (character = reader.read()) != -1; ) {
            if (character == '\n') {
                if (tooLong) {
                    throw new LongLineException();
                }
                int length = line.length();
                if (length > 0 && line.charAt(length - 1) == '\r') {
                    line.setLength(length - 1);
                }
                return line.toString();
            }
            if (line.length() < MAX_LINE_CHARS) {
                line.append((char) character);
            } else {
                tooLong = true;
            }
        }
        return null;
    }

    public void write(String line) throws IOException {
        writer.write(line);
        writer.write('\n');
        writer.flush();
    }

    public static final class LongLineException extends IOException {
        private static final long serialVersionUID = 1L;

        private LongLineException() {
            super("Message exceeds the 1024-character limit.");
        }
    }
}

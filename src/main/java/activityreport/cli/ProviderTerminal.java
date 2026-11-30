package activityreport.cli;

import org.jboss.logmanager.ExtHandler;
import org.jboss.logmanager.handlers.ConsoleHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Filter;
import java.util.logging.Handler;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Keeps background output above the foreground's normal terminal input. */
final class ProviderTerminal implements AutoCloseable {
    private static final String CSI = "\033[";
    private static final int MAX_PROMPT_ROWS = 40;
    private static final int LOG_HISTORY_ROWS = 40;
    private static final Pattern TERMINAL_CONTROLS = Pattern.compile("\\x1b\\[[0-9;]*m|\\p{Cntrl}");

    private final PrintStream terminal = System.out;
    private final Path transcript;
    private final OutputStream transcriptOutput;
    private final PrintStream progress;
    private final ByteArrayOutputStream partialLine = new ByteArrayOutputStream();
    private final Deque<String> recent = new ArrayDeque<>();
    private final List<Runnable> restoreFilters = new ArrayList<>();
    private final ScheduledExecutorService renderer = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("activity-report-log-renderer").factory());
    private final Thread shutdownHook = new Thread(this::shutdownTerminal);
    private boolean foreground = true;
    private int logRows;
    private int terminalRows;
    private boolean alternateScreen;
    private String savedTerminalMode;
    private boolean transcriptIncomplete;
    private boolean logsChanged;

    ProviderTerminal() throws IOException {
        transcript = Files.createTempFile("activity-report-providers-", ".log");
        try {
            transcriptOutput = Files.newOutputStream(transcript);
        } catch (IOException e) {
            Files.deleteIfExists(transcript);
            throw e;
        }
        progress = new PrintStream(new OutputStream() {
            @Override
            public void write(int value) {
                write(new byte[] {(byte) value}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                record(bytes, offset, length);
            }
        }, true, terminal.charset());
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        for (Handler handler : Logger.getLogger("").getHandlers()) {
            captureConsoleLogs(handler);
        }
        renderer.scheduleWithFixedDelay(this::refreshLogs, 0, 100, TimeUnit.MILLISECONDS);
    }

    PrintStream progress() {
        return progress;
    }

    private void captureConsoleLogs(Handler handler) {
        if (handler instanceof ConsoleHandler console) {
            final Filter original = console.getFilter();
            console.setFilter(record -> {
                if (original == null || original.isLoggable(record)) {
                    progress.print(console.getFormatter().format(record));
                }
                return false;
            });
            restoreFilters.add(() -> console.setFilter(original));
        }
        if (handler instanceof ExtHandler parent) {
            for (Handler child : parent.getHandlers()) {
                captureConsoleLogs(child);
            }
        }
    }

    void showPrompt(String prompt) {
        final Size size = terminalSize();
        synchronized (this) {
            restoreScreen();
            if (size == null || size.rows() < 2) {
                terminal.print(prompt);
                terminal.flush();
                return;
            }

            terminalRows = size.rows();
            final int promptRows = prompt.lines()
                .mapToInt(line -> Math.max(1, (line.length() + size.columns() - 1) / size.columns())).sum() + 2;
            final int ideal = terminalRows < 24 ? 1
                : terminalRows - Math.min(MAX_PROMPT_ROWS, terminalRows * 2 / 3);
            logRows = Math.max(1, Math.min(ideal, terminalRows - promptRows));
            alternateScreen = promptRows <= terminalRows - logRows;
            if (alternateScreen) {
                terminal.print(CSI + "?1049h" + CSI + "2J");
            } else {
                // A restricted scroll region has no scrollback. Save the whole prompt before setting the margins.
                printToScrollback(prompt);
            }
            openInputPane();
            if (alternateScreen) {
                terminal.print(prompt);
            } else {
                showInputStatus("Prompt in scrollback. Paste JSON, then END or Ctrl+D.");
            }
            terminal.flush();
        }
    }

    synchronized void showRetry(String message) {
        if (terminalRows == 2) {
            printToScrollback(message);
            openInputPane();
            showInputStatus("Response rejected. See scrollback and paste again.");
        } else {
            terminal.print(message);
        }
        terminal.flush();
    }

    private void printToScrollback(String text) {
        terminal.print(text);
        terminal.print("\n".repeat(terminalRows));
    }

    private void openInputPane() {
        drawLogs();
        if (terminalRows > 2) {
            // Restrict normal terminal echo and scrolling to the foreground pane.
            terminal.print(CSI + (logRows + 1) + ";" + terminalRows + "r");
        } else if (savedTerminalMode == null) {
            // DEC scroll margins require at least two rows. Keep the single input row still while pasting.
            final String mode = stty("-g");
            if (mode != null && stty("-echo", "-echonl") != null) {
                savedTerminalMode = mode;
            }
        }
        terminal.print(CSI + (logRows + 1) + ";1H");
    }

    private void showInputStatus(String message) {
        terminal.print(CSI + "?7l" + CSI + "2K" + message + CSI + "?7h\r");
    }

    private static Size terminalSize() {
        final String term = System.getenv("TERM");
        if (term == null || term.isBlank() || term.equals("dumb")) {
            return null;
        }
        final String dimensions = stty("size");
        if (dimensions != null) {
            final String[] fields = dimensions.split("\\s+");
            if (fields.length == 2) {
                try {
                    final int rows = Integer.parseInt(fields[0]);
                    final int columns = Integer.parseInt(fields[1]);
                    if (rows > 0 && columns > 0) {
                        return new Size(rows, columns);
                    }
                } catch (NumberFormatException ignored) {
                    // Keep prompts available when the terminal reports invalid dimensions.
                }
            }
        }
        return null;
    }

    private static String stty(String... arguments) {
        final List<String> command = new ArrayList<>(List.of("stty"));
        command.addAll(List.of(arguments));
        try {
            final Process process = new ProcessBuilder(command)
                .redirectInput(ProcessBuilder.Redirect.INHERIT)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (final var output = process.getInputStream()) {
                if (process.waitFor(1, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    return new String(output.readAllBytes(), StandardCharsets.US_ASCII).strip();
                }
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        } catch (IOException ignored) {
            // The caller can continue with the capabilities already available.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    private synchronized void record(byte[] bytes, int offset, int length) {
        if (!foreground) {
            terminal.write(bytes, offset, length);
            terminal.flush();
            return;
        }
        try {
            transcriptOutput.write(bytes, offset, length);
        } catch (IOException e) {
            transcriptIncomplete = true;
        }
        // A PrintStream write may split a line, even in the middle of a UTF-8 character.
        int start = offset;
        final int end = offset + length;
        for (int i = start; i < end; i++) {
            if (bytes[i] == '\n') {
                partialLine.write(bytes, start, i - start);
                if (recent.size() == LOG_HISTORY_ROWS) {
                    recent.removeFirst();
                }
                recent.addLast(TERMINAL_CONTROLS.matcher(partialLine.toString(terminal.charset())).replaceAll(""));
                partialLine.reset();
                logsChanged = true;
                start = i + 1;
            }
        }
        partialLine.write(bytes, start, end - start);
    }

    private synchronized void refreshLogs() {
        if (logRows > 0 && logsChanged) {
            drawLogs();
        }
    }

    private void drawLogs() {
        logsChanged = false;
        // Save the user's cursor, paint only the log rows, and restore it in the same terminal write.
        final StringBuilder frame = new StringBuilder("\0337").append(CSI).append("?7l");
        final var lines = recent.stream().skip(Math.max(0, recent.size() - logRows)).iterator();
        for (int row = 1; row <= logRows; row++) {
            frame.append(CSI).append(row).append(";1H").append(CSI).append("2K");
            if (lines.hasNext()) {
                frame.append(lines.next());
            } else if (row == 1) {
                frame.append("Fetching automated providers...");
            }
        }
        terminal.print(frame.append(CSI).append("?7h\0338"));
        terminal.flush();
    }

    synchronized void finishForeground() {
        restoreScreen();
        if (foreground) {
            foreground = false;
            try {
                transcriptOutput.close();
                Files.copy(transcript, terminal);
            } catch (IOException e) {
                transcriptIncomplete = true;
            }
            if (transcriptIncomplete) {
                terminal.println("Some automated provider logs could not be buffered.");
            }
            terminal.flush();
        }
    }

    private synchronized void restoreScreen() {
        if (logRows > 0) {
            terminal.print(CSI + "r");
            terminal.print(alternateScreen ? CSI + "?1049l" : CSI + terminalRows + ";1H\n");
            terminal.flush();
            logRows = 0;
            terminalRows = 0;
            alternateScreen = false;
        }
        if (savedTerminalMode != null) {
            stty(savedTerminalMode);
            savedTerminalMode = null;
        }
    }

    private synchronized void shutdownTerminal() {
        restoreScreen();
        try {
            transcriptOutput.close();
            Files.deleteIfExists(transcript);
        } catch (IOException ignored) {
            // Terminal restoration takes priority during JVM shutdown.
        }
    }

    @Override
    public void close() {
        renderer.shutdownNow();
        restoreFilters.forEach(Runnable::run);
        finishForeground();
        try {
            Files.deleteIfExists(transcript);
        } catch (IOException e) {
            terminal.println("Could not delete the temporary provider log: " + transcript);
        }
        Runtime.getRuntime().removeShutdownHook(shutdownHook);
    }

    private record Size(int rows, int columns) {}
}

package activityreport.util;

import java.io.PrintStream;
import java.util.concurrent.Callable;

public class ProgressLog {

    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<PrintStream> OUTPUT = new ThreadLocal<>();

    private static final boolean COLORS;
    static {
        if (System.getenv("NO_COLOR") != null) {
            COLORS = false;
        } else if ("true".equals(System.getenv("FORCE_COLOR"))) {
            COLORS = true;
        } else {
            COLORS = System.console() != null;
        }
    }

    static final String RESET = "\033[0m";
    static final String BOLD = "\033[1m";
    static final String DIM = "\033[2m";
    static final String CYAN = "\033[36m";
    static final String GREEN = "\033[32m";
    static final String YELLOW = "\033[33m";
    static final String RED = "\033[31m";

    @FunctionalInterface
    public interface Block {
        void run() throws Exception;
    }

    public static void indented(Block body) throws Exception {
        DEPTH.set(getDepth() + 1);
        try {
            body.run();
        } finally {
            DEPTH.set(getDepth() - 1);
        }
    }

    public static <T> T withOutput(PrintStream stream, Callable<T> body) throws Exception {
        final PrintStream previous = OUTPUT.get();
        OUTPUT.set(stream);
        try {
            return body.call();
        } finally {
            if (previous == null) {
                OUTPUT.remove();
            } else {
                OUTPUT.set(previous);
            }
        }
    }

    private static PrintStream output() {
        final PrintStream stream = OUTPUT.get();
        return stream == null ? System.out : stream;
    }

    static int getDepth() {
        return DEPTH.get();
    }

    static void resetDepth() {
        DEPTH.remove();
    }

    static String formatLine(boolean colors, int level, String prefix, String colorCode,
                             String format, Object... args) {
        String message = args.length > 0 ? String.format(format, args) : format;
        String indent = "  ".repeat(level);
        String c = colors && !colorCode.isEmpty() ? colorCode : "";
        String r = colors && !colorCode.isEmpty() ? RESET : "";
        if (prefix.isEmpty()) {
            return indent + c + message + r;
        }
        return indent + c + prefix + " " + message + r;
    }

    public static void blank() {
        output().println();
    }

    public static void header(String message) {
        String c = COLORS ? BOLD : "";
        String r = COLORS ? RESET : "";
        output().println(c + message + r);
    }

    public static void section(String format, Object... args) {
        output().println(formatLine(COLORS, getDepth(), "▶", BOLD + CYAN, format, args));
    }

    public static void detail(String format, Object... args) {
        output().println(formatLine(COLORS, getDepth(), "", DIM, format, args));
    }

    public static void result(String format, Object... args) {
        output().println(formatLine(COLORS, getDepth(), "✓", GREEN, format, args));
    }

    public static void resultHighlight(String format, Object... args) {
        output().println(formatLine(COLORS, getDepth(), "✓", BOLD + GREEN, format, args));
    }

    public static void info(String format, Object... args) {
        output().println(formatLine(false, getDepth(), "", "", format, args));
    }

    public static void warn(String format, Object... args) {
        output().println(formatLine(COLORS, getDepth(), "⚠", YELLOW, format, args));
    }

    public static void error(String format, Object... args) {
        output().println(formatLine(COLORS, getDepth(), "✗", RED, format, args));
    }

    public static void error(String message, Throwable t) {
        if (!message.isEmpty()) {
            output().println(formatLine(COLORS, getDepth(), "✗", RED, message));
        }
        t.printStackTrace(output());
    }
}

package mediacenter.logging;

import java.io.Console;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.logging.ConsoleHandler;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Sets up {@code java.util.logging} with a rotating file in the application data
 * directory. Technical detail belongs in this file — never on the TV screen.
 */
public final class Logging {

    /** The JavaFX application's log; each headless head names its own. */
    public static final String APPLICATION_LOG_FILE_NAME = "application.log";
    private static final int LOG_FILE_LIMIT_BYTES = 1024 * 1024;
    private static final int LOG_FILE_COUNT = 3;

    private Logging() {
    }

    /**
     * Configures the root logger.
     *
     * @param logDirectory directory to write {@code application.log} into
     * @return the log file, when file logging could be set up
     */
    public static Path configure(Path logDirectory) {
        return configure(logDirectory, APPLICATION_LOG_FILE_NAME);
    }

    /**
     * Configures the root logger, writing to a file of the given name — so that
     * several heads sharing one data directory do not rotate each other's logs.
     *
     * @return the log file, when file logging could be set up
     */
    public static Path configure(Path logDirectory, String logFileName) {
        Logger root = Logger.getLogger("");
        for (Handler handler : root.getHandlers()) {
            root.removeHandler(handler);
        }
        root.setLevel(Level.INFO);

        Formatter formatter = new SingleLineFormatter();

        ConsoleHandler console = new ConsoleHandler();
        console.setFormatter(formatter);
        // Written to a file (a service's log): UTF-8, whatever the system's
        // code page, so names in any script read back as they were. A person's
        // terminal keeps its own encoding.
        if (!toTerminal()) {
            setUtf8(console);
        }
        console.setLevel(Level.INFO);
        root.addHandler(console);

        try {
            Files.createDirectories(logDirectory);
            Path logFile = logDirectory.resolve(logFileName);
            FileHandler fileHandler = new FileHandler(
                    logFile.toString(), LOG_FILE_LIMIT_BYTES, LOG_FILE_COUNT, true);
            fileHandler.setFormatter(formatter);
            setUtf8(fileHandler);
            fileHandler.setLevel(Level.INFO);
            root.addHandler(fileHandler);
            return logFile;
        } catch (IOException | SecurityException e) {
            root.log(Level.WARNING, "File logging is unavailable, logging to the console only", e);
            return null;
        }
    }

    private static boolean toTerminal() {
        Console terminal = System.console();
        return terminal != null && terminal.isTerminal();
    }

    private static void setUtf8(Handler handler) {
        try {
            handler.setEncoding(StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException | SecurityException e) {
            // UTF-8 is always there; the default stays otherwise.
        }
    }

    /** Compact one-line records; stack traces are appended when present. */
    private static final class SingleLineFormatter extends Formatter {

        @Override
        public String format(LogRecord record) {
            StringBuilder out = new StringBuilder(160);
            out.append(String.format("%1$tF %1$tT.%1$tL", new Date(record.getMillis())))
                    .append(' ')
                    .append(String.format("%-7s", record.getLevel().getName()))
                    .append(' ')
                    .append(shortLoggerName(record.getLoggerName()))
                    .append(" - ")
                    .append(formatMessage(record))
                    .append(System.lineSeparator());
            if (record.getThrown() != null) {
                out.append(stackTrace(record.getThrown()));
            }
            return out.toString();
        }

        private static String shortLoggerName(String loggerName) {
            if (loggerName == null) {
                return "?";
            }
            int lastDot = loggerName.lastIndexOf('.');
            return lastDot < 0 ? loggerName : loggerName.substring(lastDot + 1);
        }

        private static String stackTrace(Throwable thrown) {
            java.io.StringWriter writer = new java.io.StringWriter();
            try (java.io.PrintWriter printer = new java.io.PrintWriter(writer)) {
                thrown.printStackTrace(printer);
            }
            return writer.toString();
        }
    }
}

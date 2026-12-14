package mediacenter.server;

import java.io.IOException;
import java.text.MessageFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The server's warnings and errors, and its starting and stopping, written to
 * Windows' Application event log as well as its own log file, where Event
 * Viewer and other tools watch for them. The event source is set up once, as
 * an administrator, by the script that starts the server with Windows; until
 * it is, writing fails once and is not tried again.
 */
final class WindowsEventLog extends Handler {

    private static final Logger LOG = Logger.getLogger(WindowsEventLog.class.getName());

    /** The source the install script registers. */
    static final String SOURCE = "Aurora TV server";

    /** Windows' own limit is far larger; past this an event is no longer read in Event Viewer anyway. */
    static final int MOST_CHARACTERS = 4000;

    /** Events written; the server never waits on them. */
    private final BlockingQueue<String[]> waiting = new LinkedBlockingQueue<>(256);
    private volatile boolean working = true;

    private WindowsEventLog() {
        setLevel(Level.WARNING);
        Thread.ofVirtual().name("event-log").start(this::write);
    }

    /** On Windows, a handler for the root logger; elsewhere none. */
    static Optional<WindowsEventLog> attach() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            return Optional.empty();
        }
        WindowsEventLog handler = new WindowsEventLog();
        Logger.getLogger("").addHandler(handler);
        return Optional.of(handler);
    }

    /** A note that is not a warning: the server started, or stopped. */
    void note(String message) {
        offer("Information", 1, message);
    }

    @Override
    public void publish(LogRecord record) {
        if (!isLoggable(record) || record.getLoggerName() != null
                && record.getLoggerName().equals(WindowsEventLog.class.getName())) {
            return;
        }
        String message = record.getMessage();
        try {
            if (getFormatter() != null) {
                message = getFormatter().formatMessage(record);
            } else if (record.getParameters() != null && record.getParameters().length > 0) {
                message = MessageFormat.format(message, record.getParameters());
            }
        } catch (IllegalArgumentException ignored) {
            // The message as it is, then.
        }
        if (record.getThrown() != null) {
            message = message + " (" + record.getThrown() + ")";
        }
        String source = record.getLoggerName() == null ? "" : record.getLoggerName()
                .substring(record.getLoggerName().lastIndexOf('.') + 1) + ": ";
        boolean error = record.getLevel().intValue() >= Level.SEVERE.intValue();
        offer(error ? "Error" : "Warning", error ? 3 : 2, source + message);
    }

    private void offer(String type, int id, String message) {
        if (working) {
            waiting.offer(new String[] {type, Integer.toString(id), message});
        }
    }

    private void write() {
        while (true) {
            String[] event;
            try {
                event = waiting.take();
            } catch (InterruptedException e) {
                return;
            }
            if (!working) {
                continue;
            }
            try {
                // The text goes through the environment, where nothing in it is read as a command.
                ProcessBuilder builder = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command",
                        "Write-EventLog -LogName Application -Source $env:AURORA_EVENT_SOURCE"
                                + " -EntryType $env:AURORA_EVENT_TYPE -EventId $env:AURORA_EVENT_ID"
                                + " -Message $env:AURORA_EVENT_MESSAGE -ErrorAction Stop")
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD);
                builder.environment().put("AURORA_EVENT_SOURCE", SOURCE);
                builder.environment().put("AURORA_EVENT_TYPE", event[0]);
                builder.environment().put("AURORA_EVENT_ID", event[1]);
                builder.environment().put("AURORA_EVENT_MESSAGE", plain(event[2]));
                Process process = builder.start();
                if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    process.destroy();
                    stop("Windows refused it; is the event source set up (packaging\\windows\\install-service.ps1)?");
                }
            } catch (IOException e) {
                stop(e.getMessage());
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void stop(String why) {
        working = false;
        waiting.clear();
        LOG.info(() -> "Not writing to the Windows event log: " + why);
    }

    /** One line without quotes, which the command line would take apart. */
    static String plain(String message) {
        String line = message.replace('"', '\'').replaceAll("\\s*\\R\\s*", " | ").strip();
        return line.length() > MOST_CHARACTERS ? line.substring(0, MOST_CHARACTERS - 1) + "…" : line;
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
        working = false;
    }
}

package mediacenter.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.config.DataDirectories;
import mediacenter.config.TvSettings;
import mediacenter.json.JsonException;
import mediacenter.logging.Logging;
import mediacenter.media.MediaRoot;

/**
 * Starts the television server.
 *
 * <pre>
 * aurora-tv-server [--config &lt;file&gt;]
 * </pre>
 *
 * <p>Without {@code --config} the configuration is {@code tv.json} in the
 * platform data directory. Runs until the process is stopped; a change saved
 * on the settings page restarts the server, within the same process, with
 * the saved file.
 */
public final class ServerMain {

    /** How long the page that saved a change has to get its answer before the server restarts. */
    private static final long RESTART_DELAY_MILLIS = 500;

    private ServerMain() {
    }

    public static void main(String[] args) throws InterruptedException {
        // Before anything touches the network: the selector reads one of these.
        LauncherOptions.applyWhenNative();
        Path configFile = TvSettings.defaultFile();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--config") && i + 1 < args.length) {
                configFile = Path.of(args[++i]);
            } else {
                System.err.println("Usage: aurora-tv-server [--config <file>]");
                System.exit(2);
            }
        }

        TvSettings settings;
        boolean madeNow;
        try {
            // A server just installed makes its own file, and is set up on its settings page.
            TvSettings.Created created = TvSettings.readOrCreate(configFile);
            settings = created.settings();
            madeNow = created.isNew();
        } catch (IOException | JsonException e) {
            System.err.println("Cannot use the configuration " + configFile + ": " + e.getMessage());
            System.err.println("Correct it, or move it aside for a new one to be made, or name another with --config.");
            System.exit(2);
            return;
        }

        Logging.configure(settings.stateDirectory().resolve("logs"), "tv-server.log");
        Optional<WindowsEventLog> events = WindowsEventLog.attach();
        Logger log = Logger.getLogger(ServerMain.class.getName());
        Path usedConfig = configFile;
        log.log(Level.INFO, () -> "Configuration: " + usedConfig.toAbsolutePath());
        if (madeNow) {
            log.log(Level.INFO, () -> "There were no settings, so new ones were made; add the library's folders"
                    + " on the settings page, http://<this machine>:" + settings.server().port() + "/settings");
        }
        log.log(Level.INFO, () -> "State directory: " + settings.stateDirectory().toAbsolutePath());
        for (MediaRoot root : settings.mediaRoots()) {
            log.log(Level.INFO, () -> "Media root \"" + root.displayName() + "\": " + root.path());
        }

        Path file = configFile;
        BlockingQueue<Boolean> restarts = new LinkedBlockingQueue<>();
        AtomicReference<TvServer> running = new AtomicReference<>();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            TvServer server = running.get();
            if (server != null) {
                server.close();
            }
            events.ifPresent(handler -> handler.note("The Aurora TV server stopped."));
        }, "tv-server-shutdown"));
        boolean first = true;
        while (true) {
            Optional<TvServer> server = start(file, first ? settings : null, restarts, log);
            if (server.isEmpty()) {
                if (first) {
                    System.exit(1);
                    return;
                }
                // The change the settings page saved does not start: the file
                // as it was before goes back, and the server with it.
                Path backup = file.resolveSibling(file.getFileName() + ".bak");
                log.log(Level.SEVERE, () -> "The new settings do not start; going back to " + backup);
                try {
                    Files.copy(backup, file, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    log.log(Level.SEVERE, "Could not put the previous settings back", e);
                    System.exit(1);
                    return;
                }
                server = start(file, null, restarts, log);
                if (server.isEmpty()) {
                    System.exit(1);
                    return;
                }
            }
            if (first) {
                events.ifPresent(handler -> handler.note("The Aurora TV server started, with " + usedConfig.toAbsolutePath()
                        + "; its log is in " + settings.stateDirectory().resolve("logs")));
            }
            first = false;
            running.set(server.get());
            restarts.take();
            log.info("Restarting with the saved settings");
            server.get().close();
        }
    }

    /**
     * Starts a server for the settings given, or for those in the file when
     * none are given.
     *
     * @return empty when the file cannot be read or the server cannot listen
     */
    private static Optional<TvServer> start(Path file, TvSettings given, BlockingQueue<Boolean> restarts,
            Logger log) {
        TvSettings settings = given;
        if (settings == null) {
            try {
                settings = TvSettings.read(file);
            } catch (IOException | JsonException e) {
                log.log(Level.SEVERE, "Cannot use the configuration " + file, e);
                return Optional.empty();
            }
        }
        // A moment's grace, so the page that saved the change gets its answer
        // before the server it is talking to goes.
        Runnable restartSoon = () -> Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(RESTART_DELAY_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            restarts.offer(true);
        });
        SettingsPage page = new SettingsPage(file, settings, DataDirectories.defaultDirectory(), restartSoon);
        try {
            TvServer server = new TvServer(settings, Optional.of(page));
            server.start();
            return Optional.of(server);
        } catch (IOException e) {
            log.log(Level.SEVERE, "Could not listen on " + settings.server().bindAddress()
                    + ":" + settings.server().port(), e);
            return Optional.empty();
        }
    }
}

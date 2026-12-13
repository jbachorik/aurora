package mediacenter.server;

import java.io.IOException;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;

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
 * platform data directory. Runs until the process is stopped.
 */
public final class ServerMain {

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
        try {
            settings = TvSettings.read(configFile);
        } catch (IOException | JsonException e) {
            System.err.println("Cannot use the configuration " + configFile + ": " + e.getMessage());
            System.err.println("Copy config.example.json there and adjust it, or name a file with --config.");
            System.exit(2);
            return;
        }

        Logging.configure(settings.stateDirectory().resolve("logs"), "tv-server.log");
        Logger log = Logger.getLogger(ServerMain.class.getName());
        Path usedConfig = configFile;
        log.log(Level.INFO, () -> "Configuration: " + usedConfig.toAbsolutePath());
        log.log(Level.INFO, () -> "State directory: " + settings.stateDirectory().toAbsolutePath());
        for (MediaRoot root : settings.mediaRoots()) {
            log.log(Level.INFO, () -> "Media root \"" + root.displayName() + "\": " + root.path());
        }

        TvServer server;
        try {
            server = new TvServer(settings);
        } catch (IOException e) {
            log.log(Level.SEVERE, "Could not listen on " + settings.server().bindAddress()
                    + ":" + settings.server().port(), e);
            System.exit(1);
            return;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "tv-server-shutdown"));
        server.start();
        // The HTTP server's own threads are daemons under a virtual-thread
        // executor; this one keeps the process alive until it is stopped.
        Thread.currentThread().join();
    }
}

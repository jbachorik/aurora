package mediacenter.server;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.config.TvSettings;
import mediacenter.convert.Converter;
import mediacenter.convert.FfmpegTools;
import mediacenter.convert.MediaProbe;
import mediacenter.server.FfmpegInstaller.Asset;
import mediacenter.server.FfmpegInstaller.Location;

/**
 * ffmpeg and ffprobe for the server's conversions: found when the server
 * starts, or fetched in the background when they are nowhere on this machine.
 * Until they are ready nothing is offered for converting; the rest of the
 * server does not wait for them.
 */
final class ConversionTools implements Converter.Tools, AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ConversionTools.class.getName());

    private volatile Location location;
    private volatile String problem = "ffmpeg is not set up yet";
    private final ExecutorService background = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

    /**
     * @param found   where the tools already are, if anywhere
     * @param install fetches them when they are not, if that is allowed
     */
    ConversionTools(Optional<Location> found, Optional<Callable<Location>> install) {
        this(found, install, true);
    }

    private ConversionTools(Optional<Location> found, Optional<Callable<Location>> install, boolean wanted) {
        if (found.isPresent()) {
            location = found.get();
            LOG.log(Level.INFO, () -> "Using ffmpeg at " + location.ffmpeg());
        } else if (install.isPresent()) {
            problem = "ffmpeg is being downloaded";
            background.execute(() -> {
                try {
                    location = install.get().call();
                } catch (Exception e) {
                    problem = "ffmpeg could not be downloaded: " + e.getMessage();
                    LOG.log(Level.WARNING, e, () -> problem);
                }
            });
        } else if (!wanted) {
            problem = "ffmpeg is not on this machine, and converting, which fetches it, is off";
            LOG.warning(problem);
        } else {
            problem = "ffmpeg was not found; set conversion.ffmpegPath or put it on the PATH";
            LOG.warning(problem);
        }
    }

    /**
     * The tools for these settings: looked for where the configuration says,
     * in what was fetched before, beside the server and on the {@code PATH},
     * and fetched into the state directory when none of those has them.
     */
    static ConversionTools forSettings(TvSettings settings) {
        // Looked for even with converting off: photographs, mixes and the
        // music video use it too. Only fetched when converting is on.
        TvSettings.Conversion conversion = settings.conversion();
        Path installDirectory = settings.stateDirectory().resolve("tools").resolve("ffmpeg");
        Optional<Asset> asset = FfmpegInstaller.assetForThisMachine();
        List<Path> folders = new ArrayList<>();
        folders.add(installDirectory);
        ProcessHandle.current().info().command().map(Path::of).map(Path::getParent).ifPresent(folders::add);
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        Optional<Location> found = FfmpegInstaller.find(conversion.ffmpeg(), conversion.ffprobe(), folders,
                System.getenv("PATH"), windows);
        Optional<Callable<Location>> install = Optional.empty();
        if (found.isEmpty() && conversion.enabled() && conversion.downloadFfmpeg()) {
            if (asset.isPresent()) {
                FfmpegInstaller installer =
                        new FfmpegInstaller(URI.create(conversion.ffmpegDownloadUrl()), installDirectory, asset.get());
                install = Optional.of(installer::install);
            } else {
                LOG.warning("There is no ffmpeg download for this platform; install ffmpeg yourself");
            }
        }
        return new ConversionTools(found, install, conversion.enabled());
    }

    /** The ffmpeg executable, once it is ready. */
    Optional<Path> ffmpeg() {
        return Optional.ofNullable(location).map(Location::ffmpeg);
    }

    /** Why there is no ffmpeg, while there is none. */
    String problem() {
        return location == null ? problem : "";
    }

    @Override
    public MediaProbe probe(Path file) throws IOException {
        return tools().probe(file);
    }

    @Override
    public Optional<Integer> run(List<String> command, Path directory, Duration timeout, Path log)
            throws IOException {
        return tools().run(command, directory, timeout, log);
    }

    private FfmpegTools tools() throws IOException {
        Location ready = location;
        if (ready == null) {
            throw new IOException(problem);
        }
        return new FfmpegTools(ready.ffprobe());
    }

    @Override
    public void close() {
        background.shutdownNow();
    }
}

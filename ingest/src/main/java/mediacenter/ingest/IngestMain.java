package mediacenter.ingest;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.convert.FfmpegTools;
import mediacenter.config.ScraperSettings;
import mediacenter.config.TvSettings;
import mediacenter.json.JsonException;
import mediacenter.logging.Logging;
import mediacenter.scrape.MetadataProvider;
import mediacenter.scrape.TmdbClient;
import mediacenter.scrape.TvdbClient;

/**
 * The ingest tool's command line.
 *
 * <pre>
 * aurora-ingest [--config FILE] [--dry-run] [--watch] [PATH...]
 * aurora-ingest [--config FILE] [--dry-run] --in-place DIR
 * </pre>
 *
 * <p>Without paths the configured download folders are ingested; with paths,
 * those files and folders are. {@code --dry-run} prints what would happen and
 * touches nothing. {@code --watch} keeps going, looking again at the
 * configured interval. {@code --in-place} converts library files where they
 * are and puts the originals in the library's folder of originals.
 */
public final class IngestMain {

    private static final Logger LOG = Logger.getLogger(IngestMain.class.getName());

    private IngestMain() {
    }

    /** What the command line asked for. */
    record Arguments(
            Optional<Path> config, boolean dryRun, boolean watch, Optional<Path> inPlace, List<Path> paths) {

        static Arguments parse(String[] args) {
            Optional<Path> config = Optional.empty();
            Optional<Path> inPlace = Optional.empty();
            boolean dryRun = false;
            boolean watch = false;
            List<Path> paths = new ArrayList<>();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--config" -> config = Optional.of(Path.of(valueOf(args, ++i, "--config")));
                    case "--in-place" -> inPlace = Optional.of(Path.of(valueOf(args, ++i, "--in-place")));
                    case "--dry-run" -> dryRun = true;
                    case "--watch" -> watch = true;
                    default -> {
                        if (args[i].startsWith("--")) {
                            throw new IllegalArgumentException("Unknown option " + args[i]);
                        }
                        paths.add(Path.of(args[i]));
                    }
                }
            }
            if (inPlace.isPresent() && (watch || !paths.isEmpty())) {
                throw new IllegalArgumentException(
                        "--in-place takes one folder and goes with neither --watch nor other paths");
            }
            if (watch && !paths.isEmpty()) {
                throw new IllegalArgumentException("--watch watches the configured folders; it takes no paths");
            }
            return new Arguments(config, dryRun, watch, inPlace, List.copyOf(paths));
        }

        private static String valueOf(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException(option + " needs a value");
            }
            return args[index];
        }
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out));
    }

    static int run(String[] args, PrintStream out) {
        Arguments arguments;
        try {
            arguments = Arguments.parse(args);
        } catch (IllegalArgumentException e) {
            out.println(e.getMessage());
            out.println("Usage: aurora-ingest [--config FILE] [--dry-run] [--watch] [PATH...]");
            out.println("       aurora-ingest [--config FILE] [--dry-run] --in-place DIR");
            return 2;
        }
        Path configFile = arguments.config().orElseGet(TvSettings::defaultFile);
        TvSettings settings;
        try {
            settings = TvSettings.read(configFile);
        } catch (IOException | JsonException e) {
            out.println("Cannot read the configuration " + configFile + ": " + e.getMessage());
            return 2;
        }
        TvSettings.Ingest ingest = settings.ingest();
        if (ingest.libraryRoot() == null) {
            out.println("There is no library to file into; name a media root, or ingest.libraryRoot, in " + configFile);
            return 2;
        }
        if (ingest.ffprobe().isEmpty() || !Files.isRegularFile(ingest.ffprobe().get())) {
            out.println("ffprobe was not found; set ingest.ffmpegPath (and ingest.ffprobePath) in " + configFile);
            return 2;
        }
        if (!arguments.dryRun()) {
            if (ingest.ffmpeg().isEmpty() || !Files.isRegularFile(ingest.ffmpeg().get())) {
                out.println("ffmpeg was not found; set ingest.ffmpegPath in " + configFile);
                return 2;
            }
            // A dry run writes nothing, its log included.
            Logging.configure(settings.stateDirectory().resolve("logs"), "ingest.log");
        }

        try {
            Ledger ledger = Ledger.open(ingest.ledgerFile());
            Ingestor ingestor = newIngestor(settings, ledger, out, arguments.dryRun());
            if (arguments.dryRun()) {
                out.println("Dry run: nothing is written, moved or converted.");
            }
            Ingestor.Summary summary;
            if (arguments.inPlace().isPresent()) {
                summary = ingestor.convertInPlace(arguments.inPlace().get());
            } else if (!arguments.paths().isEmpty()) {
                summary = ingestor.ingestPaths(arguments.paths());
            } else if (arguments.watch()) {
                return watch(ingestor, settings, out, arguments.dryRun());
            } else {
                summary = ingestor.ingestWatchedFolders();
            }
            report(summary, arguments.dryRun(), out);
            return summary.failed() > 0 ? 1 : 0;
        } catch (IOException e) {
            out.println(e.getMessage());
            return 2;
        }
    }

    /** Looks again and again until stopped. The library's folders are read afresh each round. */
    private static int watch(Ingestor first, TvSettings settings, PrintStream out, boolean dryRun) {
        out.println("Watching " + settings.ingest().watchedFolders() + " every "
                + settings.ingest().pollInterval().toSeconds() + " s; stop with Ctrl+C.");
        Ingestor ingestor = first;
        while (true) {
            try {
                Ingestor.Summary summary = ingestor.ingestWatchedFolders();
                if (summary.filed() + summary.partial() + summary.failed() + summary.planned() > 0) {
                    report(summary, dryRun, out);
                }
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "An ingest round failed", e);
            }
            try {
                Thread.sleep(settings.ingest().pollInterval());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return 0;
            }
            // Folders the last round made count for the next.
            ingestor = ingestor.withFreshTree();
        }
    }

    private static Ingestor newIngestor(TvSettings settings, Ledger ledger, PrintStream out, boolean dryRun) {
        TvSettings.Ingest ingest = settings.ingest();
        ScraperSettings scraper = ingest.scraper();
        Optional<Ollama> ollama = scraper.ollamaConfigured() ? Optional.of(new Ollama(scraper)) : Optional.empty();
        Optional<MetadataProvider> provider = scraper.tvdbApiKey().<MetadataProvider>map(TvdbClient::new)
                .or(() -> scraper.tmdbApiKey().map(TmdbClient::new));
        Optional<Identifier.TitleReader> reader = ollama.map(model -> model);
        Optional<CategoryAdvisor> advisor = ollama.map(model -> model);
        return new Ingestor(
                settings,
                ledger,
                new FfmpegTools(ingest.ffprobe().orElseThrow()),
                new Identifier(reader, provider),
                advisor,
                Clock.systemUTC(),
                out,
                dryRun);
    }

    private static void report(Ingestor.Summary summary, boolean dryRun, PrintStream out) {
        if (dryRun) {
            out.println(summary.planned() + " planned, " + summary.skipped() + " skipped, "
                    + summary.failed() + " unreadable.");
        } else {
            out.println(summary.filed() + " filed, " + summary.partial() + " partial, "
                    + summary.failed() + " failed, " + summary.skipped() + " skipped.");
        }
    }
}

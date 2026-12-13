package mediacenter.ingest;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.convert.ConversionPlan;
import mediacenter.convert.Converter;
import mediacenter.convert.MediaProbe;
import mediacenter.convert.SrtToVtt;
import mediacenter.config.TvSettings;
import mediacenter.convert.Converter.ConversionException;
import mediacenter.ingest.DestinationRouter.Destination;
import mediacenter.ingest.DownloadScanner.Candidate;
import mediacenter.media.TvReadiness;
import mediacenter.media.VideoFiles;

/**
 * The ingest run: every new video is identified, given a place in the library,
 * converted, filed, and its original put aside.
 *
 * <p>Two rules hold throughout.
 *
 * <p><b>Nothing is deleted and nothing is overwritten.</b> An original is
 * moved — within its own share, so it is a rename — to the folder set aside
 * for ingested originals; if something still holds it open it stays where it
 * is, the ledger notes that it is owed, and the next run tries again. A
 * destination that already exists is left alone. The only files ever removed
 * are this tool's own working copies in its work directory.
 *
 * <p><b>A dry run touches nothing.</b> It reads names and headers, and may ask
 * the language model, and prints for each file what a real run would do.
 */
final class Ingestor {

    private static final Logger LOG = Logger.getLogger(Ingestor.class.getName());

    /** What a run did, in numbers. */
    record Summary(int filed, int partial, int failed, int skipped, int planned) {

        Summary plus(Summary other) {
            return new Summary(filed + other.filed, partial + other.partial, failed + other.failed,
                    skipped + other.skipped, planned + other.planned);
        }
    }

    private static final Summary NOTHING = new Summary(0, 0, 0, 0, 0);
    private static final Summary ONE_SKIPPED = new Summary(0, 0, 0, 1, 0);
    private static final Summary ONE_PLANNED = new Summary(0, 0, 0, 0, 1);

    private final TvSettings settings;
    private final TvSettings.Ingest ingest;
    private final Ledger ledger;
    private final Converter.Tools tools;
    private final Identifier identifier;
    private final Optional<CategoryAdvisor> advisor;
    private final DestinationRouter router;
    private final Clock clock;
    private final PrintStream out;
    private final boolean dryRun;
    private final DownloadScanner scanner;
    /** What each not-yet-stable file looked like when it was last seen, within this process. */
    private final Map<Path, long[]> lastSeen = new HashMap<>();

    Ingestor(
            TvSettings settings,
            Ledger ledger,
            Converter.Tools tools,
            Identifier identifier,
            Optional<CategoryAdvisor> advisor,
            Clock clock,
            PrintStream out,
            boolean dryRun) {
        this.settings = settings;
        this.ingest = settings.ingest();
        this.ledger = ledger;
        this.tools = tools;
        this.identifier = identifier;
        this.advisor = advisor;
        // Read once per run: the folders as they are now decide where things go.
        this.router = new DestinationRouter(settings, LibraryTree.read(settings), advisor);
        this.clock = clock;
        this.out = out;
        this.dryRun = dryRun;
        this.scanner = new DownloadScanner(settings::isHidden);
    }

    /** The same run with the library's folders read again — for a watch that has since made new ones. */
    Ingestor withFreshTree() {
        Ingestor fresh = new Ingestor(settings, ledger, tools, identifier, advisor, clock, out, dryRun);
        fresh.lastSeen.putAll(lastSeen);
        return fresh;
    }

    // -- the three ways to run -------------------------------------------------------

    /** Every watched download folder. */
    Summary ingestWatchedFolders() {
        Summary summary = NOTHING;
        if (!dryRun) {
            retryPendingOriginals();
        }
        Set<Path> seen = new HashSet<>();
        for (Path folder : ingest.watchedFolders()) {
            if (!Files.isDirectory(folder)) {
                out.println("Watched folder is not reachable: " + folder);
                continue;
            }
            List<Candidate> candidates = scanner.scan(folder);
            for (Path empty : scanner.foldersWithoutVideo(folder, candidates)) {
                if (dryRun) {
                    out.println("No video in " + empty + " - skipped");
                } else if (ledger.noteFolderWithoutVideo(empty)) {
                    LOG.log(Level.INFO, () -> "No video in " + empty + " - skipped from now on");
                    out.println("No video in " + empty + " - skipped");
                    saveLedger();
                }
            }
            for (Candidate candidate : candidates) {
                seen.add(candidate.file());
                summary = summary.plus(ingestOne(candidate, true));
            }
        }
        // A watch runs for weeks: forget files that are gone, filed or not.
        lastSeen.keySet().retainAll(seen);
        return summary;
    }

    /**
     * Files or folders named on the command line, treated as downloads. Not
     * waited on: whoever names a file says it is finished.
     */
    Summary ingestPaths(List<Path> paths) {
        Summary summary = NOTHING;
        for (Path path : paths) {
            if (!Files.exists(path)) {
                out.println("Not found: " + path);
                continue;
            }
            if (!dryRun && path.toAbsolutePath().startsWith(ingest.libraryRoot())) {
                out.println("Refusing to ingest from inside the library: " + path
                        + " (use --in-place to convert library files where they are)");
                continue;
            }
            List<Candidate> candidates = scanner.scan(path);
            if (candidates.isEmpty()) {
                out.println("No video to ingest in " + path);
            }
            for (Candidate candidate : candidates) {
                summary = summary.plus(ingestOne(candidate, false));
            }
        }
        return summary;
    }

    /**
     * Converts what is already in the library, where it is: the television's
     * version takes the original's place and the original goes to the
     * library's folder of originals, under the same relative path.
     */
    Summary convertInPlace(Path directory) {
        Path library = ingest.libraryRoot();
        Path absolute = directory.toAbsolutePath();
        if (!absolute.startsWith(library)) {
            out.println("--in-place works inside the library (" + library + "), which " + directory + " is not");
            return NOTHING;
        }
        Summary summary = NOTHING;
        for (Candidate candidate : scanner.scan(absolute)) {
            summary = summary.plus(convertOneInPlace(candidate));
        }
        return summary;
    }

    // -- one download ----------------------------------------------------------------

    private Summary ingestOne(Candidate candidate, boolean waitUntilStable) {
        Path source = candidate.file();
        if (ledger.isSettled(source, candidate.size(), candidate.lastModified())) {
            if (dryRun) {
                out.println(source);
                out.println("  already ingested: " + ledger.find(source).map(Ledger.Entry::note).orElse(""));
            }
            return ONE_SKIPPED;
        }
        if (waitUntilStable && !isStable(candidate)) {
            out.println(source);
            out.println("  not finished yet: changed within the last " + ingest.stableFor().toMinutes()
                    + " minutes - left for a later run");
            return ONE_SKIPPED;
        }

        MediaProbe probe;
        try {
            probe = tools.probe(source);
        } catch (IOException e) {
            return fail(candidate, "could not be read: " + e.getMessage());
        }
        if (!probe.hasVideo()) {
            return fail(candidate, "has no video stream");
        }

        // A series that already has a folder is routed by its name alone; the
        // model and the database are only asked about what the tree cannot answer.
        Identification rough = Identifier.fromName(candidate.fileName(), candidate.folder());
        Identification identification = router.existingSeries(rough).isPresent()
                ? rough
                : identifier.identify(candidate.fileName(), candidate.folder(), probe.duration());
        Destination destination = router.route(identification, candidate.fileName());
        ConversionPlan plan = ConversionPlan.forSource(probe);
        Path originalTarget = candidate.base().resolve(ingest.ingestedFolder())
                .resolve(candidate.base().relativize(source));
        List<Path> subtitles = subtitlesOf(source);

        out.println(source);
        out.println("  identified:  " + identification.describe());
        out.println("  destination: " + destination.file() + "  (" + destination.reason() + ")");
        out.println("  conversion:  " + plan.describe(probe)
                + probe.duration().map(value -> ", " + clock(value)).orElse(""));
        for (Path subtitle : subtitles) {
            out.println("  subtitles:   " + subtitle.getFileName() + " -> "
                    + vttName(destination.file(), source, subtitle));
        }
        out.println("  original:    -> " + originalTarget);

        if (Files.exists(destination.file())) {
            out.println("  skipped: the destination already exists and is left alone");
            if (!dryRun) {
                record(candidate, Ledger.Status.FAILED, Optional.empty(), false, Optional.empty(),
                        Ledger.MAX_ATTEMPTS, "destination already exists: " + destination.file());
            }
            return ONE_SKIPPED;
        }
        if (dryRun) {
            return ONE_PLANNED;
        }

        Converter.Result result;
        Path work = null;
        try {
            work = Files.createDirectories(ingest.workDirectory().resolve(UUID.randomUUID().toString()));
            result = convertLocally(source, probe, work);
            fileAway(result.output(), destination.file());
            writeSubtitles(subtitles, source, destination.file());
        } catch (ConversionException | IOException e) {
            return fail(candidate, e.getMessage());
        } finally {
            removeWorkFiles(work);
        }

        boolean moved = moveOriginal(source, originalTarget);
        for (Path subtitle : subtitles) {
            moveOriginal(subtitle, originalTarget.resolveSibling(subtitle.getFileName().toString()));
        }
        finish(candidate, result, probe, destination.file(), moved, originalTarget, "");
        out.println(result.partial() ? "  filed, partial" : "  filed");
        if (!moved) {
            out.println("  original could not be moved yet (in use?) - will be retried");
        }
        return result.partial() ? new Summary(0, 1, 0, 0, 0) : new Summary(1, 0, 0, 0, 0);
    }

    // -- one library file, in place ---------------------------------------------------

    private Summary convertOneInPlace(Candidate candidate) {
        Path source = candidate.file();
        if (ledger.isSettled(source, candidate.size(), candidate.lastModified())) {
            return ONE_SKIPPED;
        }
        if (TvReadiness.isCandidate(candidate.fileName()) && TvReadiness.inspect(source).ready()) {
            return ONE_SKIPPED;
        }
        MediaProbe probe;
        try {
            probe = tools.probe(source);
        } catch (IOException e) {
            return fail(candidate, "could not be read: " + e.getMessage());
        }
        if (!probe.hasVideo()) {
            return fail(candidate, "has no video stream");
        }
        Path library = ingest.libraryRoot();
        ConversionPlan plan = ConversionPlan.forSource(probe);
        Path output = source.resolveSibling(VideoFiles.withoutExtension(candidate.fileName()) + ".mp4");
        Path originalTarget = library.resolve(ingest.originalsFolder()).resolve(library.relativize(source));
        // An MP4 that is not ready converts to its own name: the original has
        // to make way before the new file can take it.
        boolean sameName = output.equals(source);
        List<Path> subtitles = subtitlesOf(source);

        out.println(source);
        out.println("  conversion:  " + plan.describe(probe)
                + probe.duration().map(value -> ", " + clock(value)).orElse(""));
        out.println("  result:      " + output);
        for (Path subtitle : subtitles) {
            out.println("  subtitles:   " + subtitle.getFileName() + " -> " + vttName(output, source, subtitle));
        }
        out.println("  original:    -> " + originalTarget);

        if (!sameName && Files.exists(output)) {
            out.println("  skipped: " + output.getFileName() + " already exists beside it");
            return ONE_SKIPPED;
        }
        if (Files.exists(originalTarget)) {
            out.println("  skipped: an original of that name is already kept at " + originalTarget);
            return ONE_SKIPPED;
        }
        if (dryRun) {
            return ONE_PLANNED;
        }

        Converter.Result result;
        Path work = null;
        boolean moved;
        try {
            work = Files.createDirectories(ingest.workDirectory().resolve(UUID.randomUUID().toString()));
            result = convertLocally(source, probe, work);
            Path part = partOf(output);
            Files.copy(result.output(), part, StandardCopyOption.REPLACE_EXISTING);
            if (sameName) {
                // Only once the new file is safely on the share does the
                // original move; if it cannot, the new one waits as .part.
                moved = moveOriginal(source, originalTarget);
                if (!moved) {
                    return fail(candidate, "the original is in use and could not make way; "
                            + "the converted file waits as " + part.getFileName());
                }
                Files.move(part, output);
            } else {
                Files.move(part, output);
                moved = moveOriginal(source, originalTarget);
            }
            writeSubtitles(subtitles, source, output);
        } catch (ConversionException | IOException e) {
            return fail(candidate, e.getMessage());
        } finally {
            removeWorkFiles(work);
        }
        finish(candidate, result, probe, output, moved, originalTarget, "in place; ");
        out.println(result.partial() ? "  converted, partial" : "  converted");
        if (!moved) {
            out.println("  original could not be moved yet (in use?) - will be retried");
        }
        return result.partial() ? new Summary(0, 1, 0, 0, 0) : new Summary(1, 0, 0, 0, 0);
    }

    // -- the steps -------------------------------------------------------------------

    /**
     * Copies the source into the work directory and converts the copy.
     * Encoding straight off a network share stalls, and to ffmpeg a stall is
     * indistinguishable from a damaged file.
     */
    private Converter.Result convertLocally(Path source, MediaProbe probe, Path work)
            throws IOException, ConversionException {
        Path ffmpeg = ingest.ffmpeg()
                .orElseThrow(() -> new IOException("no ffmpeg is configured (ingest.ffmpegPath)"));
        String extension = VideoFiles.extensionOf(source.getFileName().toString());
        Path local = work.resolve("source" + (extension.isEmpty() ? "" : "." + extension));
        Files.copy(source, local);
        Converter converter = new Converter(tools, ffmpeg, ingest.ffmpegTimeout());
        return converter.convert(local, probe, work.resolve("output.mp4"));
    }

    /** Onto the share under a temporary name, then renamed: a half-copied file never looks finished. */
    private static void fileAway(Path converted, Path destination) throws IOException {
        Files.createDirectories(destination.getParent());
        if (Files.exists(destination)) {
            throw new IOException("destination already exists: " + destination);
        }
        Path part = partOf(destination);
        Files.copy(converted, part, StandardCopyOption.REPLACE_EXISTING);
        Files.move(part, destination);
    }

    private static Path partOf(Path file) {
        return file.resolveSibling(file.getFileName() + ".part");
    }

    /** A rename within the share. False when it could not be done now; nothing is ever overwritten. */
    private boolean moveOriginal(Path source, Path target) {
        try {
            if (Files.exists(target)) {
                LOG.log(Level.WARNING, () -> "Not moving " + source + ": " + target + " already exists");
                return false;
            }
            Files.createDirectories(target.getParent());
            Files.move(source, target);
            return true;
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not move " + source + " to " + target + " yet: " + e);
            return false;
        }
    }

    /** Originals an earlier run had to leave where they were. */
    private void retryPendingOriginals() {
        boolean changed = false;
        for (Ledger.Entry entry : ledger.withPendingOriginals()) {
            if (entry.originalTarget().isEmpty()) {
                continue;
            }
            if (!Files.exists(entry.source())) {
                // Someone moved or removed it by hand; there is nothing left to owe.
                ledger.record(entry.withOriginalMoved());
                changed = true;
            } else if (moveOriginal(entry.source(), entry.originalTarget().get())) {
                out.println("Moved an original left earlier: " + entry.source());
                ledger.record(entry.withOriginalMoved());
                changed = true;
            }
        }
        if (changed) {
            saveLedger();
        }
    }

    /** SubRip files that belong to a video: the same name, optionally with a language before the extension. */
    private static List<Path> subtitlesOf(Path video) {
        String base = VideoFiles.withoutExtension(video.getFileName().toString()).toLowerCase(Locale.ROOT);
        List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(video.getParent())) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString().toLowerCase(Locale.ROOT);
                if (name.endsWith(".srt") && name.startsWith(base + ".")) {
                    found.add(entry);
                }
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        found.sort(Comparator.comparing(Path::toString));
        return found;
    }

    /** "Film.en.srt" beside "Film.avi" becomes "Film.en.vtt" beside the converted file. */
    private static String vttName(Path converted, Path video, Path subtitle) {
        String videoBase = VideoFiles.withoutExtension(video.getFileName().toString());
        String subtitleBase = VideoFiles.withoutExtension(subtitle.getFileName().toString());
        String suffix = subtitleBase.substring(Math.min(videoBase.length(), subtitleBase.length()));
        return VideoFiles.withoutExtension(converted.getFileName().toString()) + suffix + ".vtt";
    }

    private void writeSubtitles(List<Path> subtitles, Path video, Path converted) {
        Charset fallback;
        try {
            fallback = Charset.forName(ingest.subtitleCharset());
        } catch (RuntimeException e) {
            fallback = StandardCharsets.ISO_8859_1;
        }
        for (Path subtitle : subtitles) {
            Path target = converted.resolveSibling(vttName(converted, video, subtitle));
            try {
                if (Files.exists(target)) {
                    continue;
                }
                String vtt = SrtToVtt.convert(Files.readAllBytes(subtitle), fallback);
                Path part = partOf(target);
                Files.writeString(part, vtt, StandardCharsets.UTF_8);
                Files.move(part, target);
            } catch (IOException | RuntimeException e) {
                // Subtitles are a nicety; the film is filed either way.
                LOG.log(Level.WARNING, e, () -> "Could not convert the subtitles " + subtitle);
            }
        }
    }

    /** Removes this run's own working copies — the only thing this tool ever deletes. */
    private void removeWorkFiles(Path work) {
        if (work == null || !work.startsWith(ingest.workDirectory()) || work.equals(ingest.workDirectory())) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(work)) {
            for (Path entry : stream) {
                Files.deleteIfExists(entry);
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not clear the work folder " + work + ": " + e);
            return;
        }
        try {
            Files.deleteIfExists(work);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not remove the work folder " + work + ": " + e);
        }
    }

    /**
     * Finished downloading: last written longer ago than the configured wait,
     * and — when this process has looked before — unchanged since.
     */
    private boolean isStable(Candidate candidate) {
        long[] now = {candidate.size(), candidate.lastModified()};
        long[] before = lastSeen.put(candidate.file(), now);
        if (before != null && (before[0] != now[0] || before[1] != now[1])) {
            return false;
        }
        Duration age = Duration.between(Instant.ofEpochMilli(candidate.lastModified()), clock.instant());
        return age.compareTo(ingest.stableFor()) >= 0;
    }

    private void finish(Candidate candidate, Converter.Result result, MediaProbe probe, Path filedAs,
            boolean moved, Path originalTarget, String prefix) {
        String note = prefix + result.plan().describe(probe)
                + (result.partial() ? "; damaged source, part of the running time is missing" : "")
                + (moved ? "" : "; original still in place, to be moved later");
        record(candidate, result.partial() ? Ledger.Status.PARTIAL : Ledger.Status.DONE, Optional.of(filedAs),
                !moved, moved ? Optional.empty() : Optional.of(originalTarget), 1, note);
    }

    private Summary fail(Candidate candidate, String reason) {
        out.println(candidate.file());
        out.println("  failed: " + reason);
        if (!dryRun) {
            int attempts = ledger.attempts(candidate.file(), candidate.size(), candidate.lastModified()) + 1;
            record(candidate, Ledger.Status.FAILED, Optional.empty(), false, Optional.empty(), attempts, reason);
        }
        return new Summary(0, 0, 1, 0, 0);
    }

    private void record(Candidate candidate, Ledger.Status status, Optional<Path> destination,
            boolean originalPending, Optional<Path> originalTarget, int attempts, String note) {
        ledger.record(new Ledger.Entry(candidate.file(), candidate.size(), candidate.lastModified(), status,
                destination, originalPending, originalTarget, attempts, note, clock.instant()));
        saveLedger();
    }

    private void saveLedger() {
        try {
            ledger.save();
        } catch (IOException e) {
            LOG.log(Level.SEVERE, "Could not save the ledger", e);
            out.println("WARNING: the ledger could not be saved: " + e.getMessage());
        }
    }

    private static String clock(Duration duration) {
        long seconds = duration.toSeconds();
        return String.format("%d:%02d:%02d", seconds / 3600, seconds % 3600 / 60, seconds % 60);
    }
}

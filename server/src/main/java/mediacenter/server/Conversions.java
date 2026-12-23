package mediacenter.server;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import mediacenter.config.TvSettings;
import mediacenter.convert.ConversionPlan;
import mediacenter.convert.ConversionPlan.SubtitleOutput;
import mediacenter.convert.Converter;
import mediacenter.convert.MediaProbe;
import mediacenter.convert.SrtToVtt;
import mediacenter.json.JsonException;
import mediacenter.json.JsonFiles;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNull;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.media.FilmParts;
import mediacenter.media.TvReadiness;
import mediacenter.media.TvReadiness.Verdict;
import mediacenter.media.VideoFiles;

/**
 * Converts a video the television cannot play when someone asks to watch it,
 * and then puts the result in its place.
 *
 * <p>One encode, two results: an HLS stream the television plays while the
 * encode is still going, and the finished MP4 with every audio track. Text
 * subtitles inside the file become WebVTT files beside it. One conversion runs
 * at a time; the rest wait their turn. A conversion carries on when the viewer
 * stops watching — the work is the same whether anyone is looking.
 *
 * <p>The original is deleted only after the result has passed every check: it
 * runs as long as the original, it has as many audio tracks, the television
 * test passes on it, and, unless switched off, it decodes from end to end
 * without an error. The copy on the share is checked again before the
 * original goes. A file with picture subtitles is streamed but not replaced,
 * because an MP4 for a television cannot carry them.
 *
 * <p>The swap on the share is written to a journal first, so a server that
 * stops half-way finishes or undoes it when it starts again. At every moment
 * at least one complete copy of the film is on the share.
 *
 * <p>A film in parts ({@code Film.cd1.avi}, {@code Film.cd2.avi}) is read
 * as one and becomes one file, {@code Film.mp4}; the result must run as long
 * as the parts together, and every part goes once it is in place.
 *
 * <p>A video in a stream-only folder is converted the same way but only to be
 * watched: nothing is checked, swapped or written beside it, and the finished
 * file stays in the work directory, served from there, until nobody has asked
 * for it in a while.
 */
final class Conversions implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(Conversions.class.getName());

    /** How long the live stream of a finished conversion is kept for someone still watching it. */
    static final Duration KEEP_FINISHED_STREAM = Duration.ofMinutes(30);

    /** The name the copy has on the share before it is complete; no video extension, so never listed. */
    static final String PART_SUFFIX = ".aurora-part";

    /** The name an unready MP4 has while its replacement, of the same name, is put in place. */
    static final String ASIDE_SUFFIX = ".aurora-old";

    private static final int MAX_SUBTITLE_TRACKS = 20;

    /** Segments a live playlist must list before it is offered: a little to buffer. */
    private static final int MIN_LIVE_SEGMENTS = 2;

    enum State { QUEUED, CONVERTING, VERIFYING, FILING, DONE, FAILED }

    /**
     * What a conversion is doing, for the page.
     *
     * @param progress    how much of the film is encoded, 0 to 1
     * @param streaming   whether the live stream has something to play
     * @param subtitles   the WebVTT files beside the live stream
     * @param resultName  the name of the file that took the original's place
     * @param watchFile   in a stream-only conversion that has finished, the
     *                    finished file's name among the live stream's files
     */
    record Status(
            String id,
            State state,
            double progress,
            Optional<String> reason,
            Optional<Duration> duration,
            boolean streaming,
            List<String> subtitles,
            Optional<String> resultName,
            Optional<String> watchFile) {
    }

    private final class Job {
        /** The first part, by which the conversion is known. */
        final Path source;
        /** Every part, the first first; only the source for a film in one file. */
        final List<Path> parts;
        final String id;
        final Path directory;
        /** Whether the result takes the original's place; otherwise it is only watched. */
        final boolean replace;
        volatile State state = State.QUEUED;
        volatile String reason;
        volatile Duration duration;
        volatile String resultName;
        /** Each subtitle track's file name in the work folder, and the name it gets beside the video. */
        volatile Map<String, String> subtitles = Map.of();
        volatile long touched;

        Job(List<Path> parts, boolean replace) {
            this.parts = List.copyOf(parts);
            this.source = parts.getFirst();
            this.replace = replace;
            this.id = idOf(source);
            this.directory = settings.workDirectory().resolve(id);
            this.touched = clock.getAsLong();
        }

        Status status() {
            return new Status(id, state, progress(this), Optional.ofNullable(reason), Optional.ofNullable(duration),
                    state != State.QUEUED && playable(directory.resolve(ConversionPlan.LIVE_PLAYLIST)),
                    List.copyOf(subtitles.keySet()), Optional.ofNullable(resultName),
                    watchable() ? Optional.of(ConversionPlan.LIVE_OUTPUT) : Optional.empty());
        }

        /** A stream-only conversion that finished and whose file is still kept. */
        boolean watchable() {
            return !replace && state == State.DONE && Files.isRegularFile(directory.resolve(ConversionPlan.LIVE_OUTPUT));
        }
    }

    /** A check that failed; the message is for a person. */
    private static final class Refusal extends Exception {
        private static final long serialVersionUID = 1L;

        Refusal(String message) {
            super(message);
        }
    }

    private final TvSettings.Conversion settings;
    private final Path journalFile;
    private final Converter.Tools tools;
    private final Supplier<Optional<Path>> ffmpeg;
    private final Function<Path, Verdict> readiness;
    private final ToLongFunction<Path> freeSpace;
    private final BiConsumer<Path, Path> replaced;
    private final LongSupplier clock;
    private final Map<Path, Job> jobs = new ConcurrentHashMap<>();
    private final Map<String, Job> byId = new ConcurrentHashMap<>();
    private final Map<Path, Path> replacements = new ConcurrentHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private final ScheduledExecutorService janitor =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    /**
     * @param journalFile where the swaps under way are written down
     * @param replaced    told when a file has taken another's place: watched
     *                    marks and resume points move, the folder is listed
     *                    again
     */
    Conversions(TvSettings.Conversion settings, Path journalFile, Converter.Tools tools,
            BiConsumer<Path, Path> replaced) {
        this(settings, journalFile, tools, settings::ffmpeg, TvReadiness::inspect, Conversions::usableSpace,
                replaced, System::currentTimeMillis);
    }

    /**
     * @param ffmpeg where ffmpeg is, once it is there: until then nothing is
     *               offered for converting
     */
    Conversions(TvSettings.Conversion settings, Path journalFile, Converter.Tools tools,
            Supplier<Optional<Path>> ffmpeg, BiConsumer<Path, Path> replaced) {
        this(settings, journalFile, tools, ffmpeg, TvReadiness::inspect, Conversions::usableSpace, replaced,
                System::currentTimeMillis);
    }

    Conversions(TvSettings.Conversion settings, Path journalFile, Converter.Tools tools,
            Supplier<Optional<Path>> ffmpeg, Function<Path, Verdict> readiness, ToLongFunction<Path> freeSpace,
            BiConsumer<Path, Path> replaced, LongSupplier clock) {
        this.settings = settings;
        this.journalFile = journalFile;
        this.tools = tools;
        this.ffmpeg = ffmpeg;
        this.readiness = readiness;
        this.freeSpace = freeSpace;
        this.replaced = replaced;
        this.clock = clock;
        if (settings.enabled()) {
            recover();
            clearWorkDirectory();
            janitor.scheduleWithFixedDelay(this::forgetIdleStreams, 1, 1, TimeUnit.MINUTES);
        }
    }

    /** Whether this video, at this path relative to its media root, may be converted. */
    boolean allows(String relativePath, String fileName) {
        return settings.enabled() && ffmpeg.get().isPresent() && settings.allows(relativePath)
                && VideoFiles.isVideoFileName(fileName);
    }

    /** Whether a converted video at this path takes the original's place, or is only watched. */
    boolean replaces(String relativePath) {
        return settings.replaces(relativePath);
    }

    /**
     * Starts converting a video unless that is already under way or done, and
     * says how it is going. A conversion that failed is tried again, and so is
     * a stream-only one whose finished file has since been cleared away.
     *
     * @param replace whether the result takes the original's place; otherwise
     *                it is only watched
     */
    Status request(Path source, boolean replace) {
        return request(List.of(source), replace);
    }

    /**
     * As {@link #request(Path, boolean)}, for a film in parts: they are read
     * one after another and become one file. The conversion is known by the
     * first part.
     */
    Status request(List<Path> parts, boolean replace) {
        Job job = jobs.compute(parts.getFirst(), (key, existing) -> {
            boolean gone = existing != null && !existing.replace && existing.state == State.DONE
                    && !existing.watchable();
            if (existing != null && existing.state != State.FAILED && !gone) {
                return existing;
            }
            if (existing != null) {
                byId.remove(existing.id);
            }
            Job fresh = new Job(parts, replace);
            byId.put(fresh.id, fresh);
            worker.execute(() -> convert(fresh));
            return fresh;
        });
        job.touched = clock.getAsLong();
        return job.status();
    }

    Optional<Status> status(Path source) {
        return Optional.ofNullable(jobs.get(source)).map(Job::status);
    }

    /** One conversion asked for since the server started: its video, and how it is going. */
    record Listed(Path source, Status status) {
    }

    /** Every conversion asked for since the server started, those still to finish first. */
    List<Listed> all() {
        return jobs.values().stream()
                .map(job -> new Listed(job.source, job.status()))
                .sorted(Comparator.comparing((Listed listed) -> switch (listed.status().state()) {
                    case CONVERTING, VERIFYING, FILING -> 0;
                    case QUEUED -> 1;
                    case FAILED -> 2;
                    case DONE -> 3;
                }).thenComparing(listed -> listed.source().getFileName().toString()))
                .toList();
    }

    /** The file that took this one's place, when a conversion replaced it. */
    Optional<Path> replacement(Path source) {
        return Optional.ofNullable(replacements.get(source));
    }

    /**
     * A file of a live stream: the playlist, a segment or a subtitle track.
     *
     * @return empty for a stream that is gone or a name that is not one of its files
     */
    Optional<Path> liveFile(String id, String name) {
        Job job = byId.get(id);
        if (job == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]*") || name.contains("..")) {
            return Optional.empty();
        }
        job.touched = clock.getAsLong();
        Path file = job.directory.resolve(name);
        return Files.isRegularFile(file) ? Optional.of(file) : Optional.empty();
    }

    @Override
    public void close() {
        Shutdown.now(worker, janitor);
    }

    // -- one conversion ------------------------------------------------------------

    private void convert(Job job) {
        Path output = job.directory.resolve(ConversionPlan.LIVE_OUTPUT);
        try {
            deleteTree(job.directory);
            Files.createDirectories(job.directory);
            job.state = State.CONVERTING;
            boolean joining = job.parts.size() > 1;
            MediaProbe probe = joining ? probeParts(job.parts) : tools.probe(job.source);
            if (!probe.hasVideo()) {
                throw new Refusal("ffprobe found no picture in it");
            }
            job.duration = probe.duration().orElse(null);
            long size = 0;
            for (Path part : job.parts) {
                size += Files.size(part);
            }
            if (job.replace) {
                ensureRoom(job.source.getParent(), size);
            } else {
                ensureWorkRoom(size);
            }

            String base = VideoFiles.withoutExtension(job.source.getFileName().toString());
            // A film in parts keeps the subtitle files beside its parts, not the tracks inside them.
            List<SubtitleOutput> named = joining ? List.of()
                    : subtitleOutputs(probe, base, namesIn(job.source.getParent()));
            // Plain names in the work folder, where they are also served from;
            // the video's own name only once they go beside it.
            Map<String, String> names = new LinkedHashMap<>();
            List<SubtitleOutput> subtitles = new ArrayList<>();
            for (SubtitleOutput track : named) {
                String workName = "sub-" + track.index() + ".vtt";
                names.put(workName, track.fileName());
                subtitles.add(new SubtitleOutput(track.index(), workName));
            }
            job.subtitles = names;
            ConversionPlan plan = ConversionPlan.forSource(probe);
            LOG.log(Level.INFO, () -> (job.replace ? "Converting " : "Converting to watch ") + job.source + ": "
                    + plan.describe(probe));
            Path log = job.directory.resolve("ffmpeg.log");
            List<String> command;
            if (joining) {
                Path list = job.directory.resolve("parts.txt");
                Files.writeString(list, ConversionPlan.partsList(job.parts), StandardCharsets.UTF_8);
                command = plan.joiningLiveCommand(ffmpegPath(), list, subtitles);
            } else {
                command = plan.liveCommand(ffmpegPath(), job.source, subtitles);
            }
            Optional<Integer> exit = tools.run(command, job.directory, settings.timeout(), log);
            if (exit.isEmpty()) {
                throw new Refusal("the conversion ran past its time limit");
            }
            if (exit.get() != 0) {
                throw new Refusal("ffmpeg failed: " + lastLine(log));
            }

            if (!job.replace) {
                job.state = State.DONE;
                LOG.log(Level.INFO, () -> "Converted " + job.source + " to watch; the original stays as it is");
                return;
            }

            job.state = State.VERIFYING;
            verify(job, probe, output);
            if (probe.hasPictureSubtitles()) {
                throw new Refusal("kept the original: its picture subtitles cannot go into an MP4");
            }

            job.state = State.FILING;
            Path target = swap(job, output);
            job.resultName = target.getFileName().toString();
            // Gone before it is said to be done, for whoever looks then.
            if (!job.watchable()) {
                Files.deleteIfExists(output);
            }
            job.state = State.DONE;
            LOG.log(Level.INFO, () -> "Replaced " + job.source + " with " + target);
        } catch (Refusal e) {
            fail(job, e.getMessage());
        } catch (IOException e) {
            fail(job, "the conversion could not finish: " + e.getMessage());
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Conversion of " + job.source + " broke");
            fail(job, "the conversion broke: " + e);
        } finally {
            // The stream stays for whoever is still watching it; the finished
            // file has either gone to the library or is not wanted — unless it
            // is a stream-only one, which is played from here.
            if (!job.watchable()) {
                try {
                    Files.deleteIfExists(output);
                } catch (IOException e) {
                    LOG.log(Level.FINE, e, () -> "Could not delete " + output);
                }
            }
            job.touched = clock.getAsLong();
        }
    }

    private Path ffmpegPath() throws IOException {
        return ffmpeg.get().orElseThrow(() -> new IOException("ffmpeg is not available"));
    }

    /**
     * What ffprobe says of a film's parts, as of one film: the first part's
     * streams, running as long as all of them. Parts that differ in their
     * picture or their audio tracks cannot be read as one.
     */
    private MediaProbe probeParts(List<Path> parts) throws IOException, Refusal {
        MediaProbe first = tools.probe(parts.getFirst());
        Duration total = Duration.ZERO;
        boolean known = true;
        boolean pictureSubtitles = false;
        for (Path part : parts) {
            MediaProbe probe = part.equals(parts.getFirst()) ? first : tools.probe(part);
            if (!probe.hasVideo()) {
                throw new Refusal("ffprobe found no picture in " + part.getFileName());
            }
            if (!probe.videoCodec().equals(first.videoCodec()) || probe.audioCodecs().size() != first.audioCodecs().size()) {
                throw new Refusal(part.getFileName() + " is made differently from " + parts.getFirst().getFileName()
                        + ", so the parts cannot be joined");
            }
            pictureSubtitles |= probe.hasPictureSubtitles();
            known &= probe.duration().isPresent();
            total = total.plus(probe.duration().orElse(Duration.ZERO));
        }
        if (pictureSubtitles) {
            throw new Refusal("kept the parts: their picture subtitles cannot go into an MP4");
        }
        return new MediaProbe(first.videoCodec(), first.audioCodecs(), List.of(), first.container(),
                known ? Optional.of(total) : Optional.empty());
    }

    private void fail(Job job, String reason) {
        job.reason = reason;
        job.state = State.FAILED;
        LOG.log(Level.WARNING, () -> "Did not replace " + job.source + ": " + reason);
    }

    private void verify(Job job, MediaProbe source, Path output) throws Refusal, IOException {
        if (!Files.isRegularFile(output)) {
            throw new Refusal("ffmpeg wrote no file");
        }
        MediaProbe result = tools.probe(output);
        if (!result.hasVideo()) {
            throw new Refusal("the result has no picture");
        }
        if (!Converter.sameDuration(source.duration(), result.duration())) {
            throw new Refusal("the result runs " + seconds(result.duration()) + ", the original "
                    + seconds(source.duration()));
        }
        if (result.audioCodecs().size() != source.audioCodecs().size()) {
            throw new Refusal("the result has " + result.audioCodecs().size() + " audio tracks, the original "
                    + source.audioCodecs().size());
        }
        Verdict verdict = readiness.apply(output);
        if (!verdict.ready()) {
            throw new Refusal("the result would not play on the television: " + verdict.reason());
        }
        if (settings.verifyDecode()) {
            Path log = job.directory.resolve("decode.log");
            Optional<Integer> exit = tools.run(List.of(
                            ffmpegPath().toString(), "-hide_banner", "-nostdin",
                            "-v", "error", "-xerror", "-i", output.toString(), "-map", "0", "-f", "null", "-"),
                    job.directory, settings.timeout(), log);
            if (exit.isEmpty() || exit.get() != 0) {
                throw new Refusal("the result does not decode cleanly: " + lastLine(log));
            }
        }
    }

    private void ensureRoom(Path folder, long bytes) throws Refusal {
        long free = freeSpace.applyAsLong(folder);
        if (free >= 0 && free < bytes + settings.minimumFreeSpace()) {
            throw new Refusal("not enough free space beside it (" + gigabytes(free) + " free, "
                    + gigabytes(bytes + settings.minimumFreeSpace()) + " needed)");
        }
    }

    /** Room in the work directory for a stream-only result, which never goes to the share. */
    private void ensureWorkRoom(long bytes) throws Refusal {
        long free = freeSpace.applyAsLong(settings.workDirectory());
        if (free >= 0 && free < bytes) {
            throw new Refusal("not enough free space in the work folder (" + gigabytes(free) + " free, "
                    + gigabytes(bytes) + " needed)");
        }
    }

    /**
     * Each text subtitle track's file name: {@code Film.cze.vtt}, or
     * {@code Film.vtt} for the first without a language; never a name already
     * taken in the folder.
     */
    static List<SubtitleOutput> subtitleOutputs(MediaProbe probe, String base, Set<String> takenNames) {
        Set<String> taken = new HashSet<>();
        for (String name : takenNames) {
            taken.add(name.toLowerCase(Locale.ROOT));
        }
        List<SubtitleOutput> outputs = new ArrayList<>();
        for (MediaProbe.Subtitle subtitle : probe.textSubtitles()) {
            if (outputs.size() == MAX_SUBTITLE_TRACKS) {
                break;
            }
            Optional<String> language = subtitle.language().filter(tag -> tag.matches("[a-z]{2,3}"));
            String name = language.map(tag -> base + "." + tag + ".vtt").orElse(base + ".vtt");
            for (int n = 2; taken.contains(name.toLowerCase(Locale.ROOT)); n++) {
                name = base + "." + language.orElse("und") + "-s" + n + ".vtt";
            }
            taken.add(name.toLowerCase(Locale.ROOT));
            outputs.add(new SubtitleOutput(subtitle.index(), name));
        }
        return outputs;
    }

    // -- the swap ------------------------------------------------------------------

    /**
     * One swap, as the journal keeps it.
     *
     * @param others a film in parts' parts after the first, which go with it
     */
    record Swap(Path source, Path target, Optional<Path> aside, List<Path> others) {

        Swap {
            others = List.copyOf(others);
        }

        Swap(Path source, Path target, Optional<Path> aside) {
            this(source, target, aside, List.of());
        }

        Path part() {
            return target.resolveSibling(target.getFileName() + PART_SUFFIX);
        }

        /** The file that is the original while the swap is under way. */
        Path original() {
            return aside.orElse(source);
        }
    }

    private Path swap(Job job, Path output) throws Refusal, IOException {
        Path source = job.source;
        Path folder = source.getParent();
        String sourceName = source.getFileName().toString();
        boolean joining = job.parts.size() > 1;
        boolean sameName = !joining && VideoFiles.extensionOf(sourceName).equals("mp4");
        Path target = sameName ? source : folder.resolve(joining ? joinedName(job.parts)
                : VideoFiles.withoutExtension(sourceName) + ".mp4");
        if (!sameName && Files.exists(target)) {
            throw new Refusal("a file named " + target.getFileName() + " is already beside it");
        }
        long size = Files.size(output);
        ensureRoom(folder, size);
        Swap swap = new Swap(source, target,
                sameName ? Optional.of(folder.resolve(sourceName + ASIDE_SUFFIX)) : Optional.empty(),
                job.parts.subList(1, job.parts.size()));

        journal(swap, true);
        Files.copy(output, swap.part(), StandardCopyOption.REPLACE_EXISTING);
        if (Files.size(swap.part()) != size) {
            Files.deleteIfExists(swap.part());
            journal(swap, false);
            throw new Refusal("the copy on the share came out the wrong size");
        }
        if (swap.aside().isPresent()) {
            move(source, swap.aside().get());
        }
        move(swap.part(), target);
        if (Files.size(target) != size || !readiness.apply(target).ready()) {
            undo(swap);
            journal(swap, false);
            throw new Refusal("the copy on the share did not read back as it should");
        }

        for (Map.Entry<String, String> subtitle : job.subtitles.entrySet()) {
            Path written = job.directory.resolve(subtitle.getKey());
            Path vtt = folder.resolve(subtitle.getValue());
            if (!Files.exists(vtt) && Files.isRegularFile(written)) {
                Files.copy(written, vtt);
            }
        }
        convertSubtitlesBeside(source);
        finish(swap);
        return target;
    }

    /** The original goes, and everything that pointed at it now points at the new file. */
    private void finish(Swap swap) {
        try {
            for (Path other : swap.others()) {
                Files.deleteIfExists(other);
            }
            Files.deleteIfExists(swap.original());
        } catch (IOException e) {
            // The journal keeps the swap; the next start deletes it.
            LOG.log(Level.WARNING, e, () -> "Could not delete the original " + swap.original());
            replacements.put(swap.source(), swap.target());
            replaced.accept(swap.source(), swap.target());
            return;
        }
        journal(swap, false);
        if (!swap.source().equals(swap.target())) {
            replacements.put(swap.source(), swap.target());
        }
        for (Path other : swap.others()) {
            replacements.put(other, swap.target());
        }
        replaced.accept(swap.source(), swap.target());
    }

    /** Takes the new file away and puts the original back where it was. */
    private void undo(Swap swap) throws IOException {
        Files.deleteIfExists(swap.part());
        if (swap.aside().isPresent()) {
            if (Files.exists(swap.aside().get())) {
                Files.deleteIfExists(swap.target());
                move(swap.aside().get(), swap.source());
            }
        } else if (Files.exists(swap.source())) {
            // Only while the original is still there: past that point the
            // new file is the only copy.
            Files.deleteIfExists(swap.target());
        }
    }

    /**
     * Subtitles beside the original as SubRip ({@code Film.srt},
     * {@code Film.en.srt}) are given a WebVTT twin the television can show.
     * The SubRip files stay.
     */
    private void convertSubtitlesBeside(Path source) {
        String base = VideoFiles.withoutExtension(source.getFileName().toString()).toLowerCase(Locale.ROOT);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(source.getParent())) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                String lower = name.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".srt") || !(lower.equals(base + ".srt") || lower.startsWith(base + "."))) {
                    continue;
                }
                Path vtt = file.resolveSibling(name.substring(0, name.length() - ".srt".length()) + ".vtt");
                if (!Files.exists(vtt)) {
                    Files.writeString(vtt, SrtToVtt.convert(Files.readAllBytes(file),
                            Charset.forName(settings.subtitleCharset())), StandardCharsets.UTF_8);
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Could not convert the subtitles beside " + source);
        }
    }

    // -- the journal ---------------------------------------------------------------

    private synchronized void journal(Swap swap, boolean add) {
        List<Swap> swaps = readJournal();
        swaps.removeIf(existing -> existing.source().equals(swap.source()));
        if (add) {
            swaps.add(swap);
        }
        List<JsonValue> entries = new ArrayList<>();
        for (Swap each : swaps) {
            Map<String, JsonValue> members = new LinkedHashMap<>();
            members.put("source", new JsonString(each.source().toString()));
            members.put("target", new JsonString(each.target().toString()));
            members.put("aside", each.aside().<JsonValue>map(path -> new JsonString(path.toString()))
                    .orElse(JsonNull.INSTANCE));
            if (!each.others().isEmpty()) {
                members.put("others", new JsonArray(each.others().stream()
                        .<JsonValue>map(path -> new JsonString(path.toString())).toList()));
            }
            entries.add(new JsonObject(members));
        }
        try {
            Files.createDirectories(journalFile.getParent());
            JsonFiles.write(journalFile, new JsonObject(Map.of("swaps", new JsonArray(entries))));
        } catch (IOException e) {
            LOG.log(Level.WARNING, e, () -> "Could not write " + journalFile);
        }
    }

    private List<Swap> readJournal() {
        List<Swap> swaps = new ArrayList<>();
        try {
            Optional<JsonObject> document = JsonFiles.readObject(journalFile);
            if (document.isEmpty()) {
                return swaps;
            }
            for (JsonObject entry : document.get().objectArray("swaps")) {
                Optional<String> source = entry.nonBlankString("source");
                Optional<String> target = entry.nonBlankString("target");
                if (source.isPresent() && target.isPresent()) {
                    List<Path> others = new ArrayList<>();
                    if (entry.get("others").orElse(null) instanceof JsonArray(List<JsonValue> elements)) {
                        for (JsonValue element : elements) {
                            if (element instanceof JsonString(String other) && !other.isBlank()) {
                                others.add(Path.of(other));
                            }
                        }
                    }
                    swaps.add(new Swap(Path.of(source.get()), Path.of(target.get()),
                            entry.nonBlankString("aside").map(Path::of), others));
                }
            }
        } catch (IOException | JsonException e) {
            LOG.log(Level.WARNING, e, () -> "Could not read " + journalFile);
        }
        return swaps;
    }

    /**
     * Finishes or undoes the swaps a stopped server left half-way: a complete
     * new file that reads back as ready keeps its place and the original
     * goes; anything less is taken away and the original put back.
     */
    private void recover() {
        for (Swap swap : readJournal()) {
            try {
                Files.deleteIfExists(swap.part());
                boolean originalStillAside = swap.aside().map(Files::exists).orElse(true);
                boolean newFileInPlace = swap.aside().isPresent()
                        ? originalStillAside && Files.isRegularFile(swap.target())
                        : Files.isRegularFile(swap.target());
                if (newFileInPlace && readiness.apply(swap.target()).ready()) {
                    LOG.log(Level.INFO, () -> "Finishing the replacement of " + swap.source());
                    finish(swap);
                } else {
                    LOG.log(Level.INFO, () -> "Undoing the unfinished replacement of " + swap.source());
                    undo(swap);
                    journal(swap, false);
                }
            } catch (IOException | RuntimeException e) {
                LOG.log(Level.WARNING, e, () -> "Could not settle the replacement of " + swap.source());
            }
        }
    }

    // -- housekeeping --------------------------------------------------------------

    private void clearWorkDirectory() {
        if (!Files.isDirectory(settings.workDirectory())) {
            return;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(settings.workDirectory())) {
            for (Path child : children) {
                if (child.getFileName().toString().matches("[0-9a-f]{16}")) {
                    deleteTree(child);
                }
            }
        } catch (IOException e) {
            LOG.log(Level.WARNING, e, () -> "Could not clear " + settings.workDirectory());
        }
    }

    /** Deletes the stream of a finished conversion nobody has asked for in a while. */
    void forgetIdleStreams() {
        long now = clock.getAsLong();
        for (Job job : jobs.values()) {
            boolean finished = job.state == State.DONE || job.state == State.FAILED;
            if (finished && now - job.touched > KEEP_FINISHED_STREAM.toMillis() && Files.exists(job.directory)) {
                try {
                    deleteTree(job.directory);
                } catch (IOException e) {
                    LOG.log(Level.FINE, e, () -> "Could not delete " + job.directory);
                }
            }
        }
    }

    // -- helpers -------------------------------------------------------------------

    private double progress(Job job) {
        return switch (job.state) {
            case QUEUED -> 0;
            case VERIFYING, FILING, DONE -> 1;
            case CONVERTING, FAILED -> {
                Duration duration = job.duration;
                if (duration == null || duration.isZero()) {
                    yield 0;
                }
                yield Math.min(1, encodedMicros(job.directory.resolve(ConversionPlan.LIVE_PROGRESS))
                        / 1000.0 / duration.toMillis());
            }
        };
    }

    /**
     * Whether a live playlist has enough in it to start playing: a player
     * handed one that lists no segment yet gives up rather than waiting.
     */
    static boolean playable(Path playlist) {
        try (Stream<String> lines = Files.lines(playlist, StandardCharsets.UTF_8)) {
            return lines.filter(line -> line.startsWith("#EXTINF") || line.startsWith("#EXT-X-ENDLIST"))
                    .limit(MIN_LIVE_SEGMENTS)
                    .count() >= MIN_LIVE_SEGMENTS;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The last position ffmpeg reported, from its {@code -progress} file. */
    static long encodedMicros(Path progressFile) {
        try (Stream<String> lines = Files.lines(progressFile, StandardCharsets.UTF_8)) {
            return lines.filter(line -> line.startsWith("out_time_us="))
                    .map(line -> line.substring("out_time_us=".length()).trim())
                    .filter(value -> value.matches("\\d+"))
                    .mapToLong(Long::parseLong)
                    .reduce((first, second) -> second)
                    .orElse(0);
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    /** The one file a film in parts becomes: its name without the part, or else its folder's. */
    static String joinedName(List<Path> parts) {
        List<String> names = parts.stream().map(part -> part.getFileName().toString()).toList();
        Path folder = parts.getFirst().getParent();
        String folderName = folder == null || folder.getFileName() == null ? "Film" : folder.getFileName().toString();
        return FilmParts.of(names.getFirst(), names)
                .map(film -> film.joinedName(folderName, "mp4"))
                .orElse(folderName + ".mp4");
    }

    static String idOf(Path source) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(source.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Set<String> namesIn(Path folder) throws IOException {
        Set<String> names = new HashSet<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
            for (Path file : files) {
                names.add(file.getFileName().toString());
            }
        }
        return names;
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to);
        }
    }

    private static void deleteTree(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static long usableSpace(Path folder) {
        try {
            return Files.getFileStore(folder).getUsableSpace();
        } catch (IOException e) {
            return -1;
        }
    }

    private static String lastLine(Path log) {
        try {
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8).stream()
                    .filter(line -> !line.isBlank()).toList();
            return lines.isEmpty() ? "no message" : lines.getLast().trim();
        } catch (IOException | RuntimeException e) {
            return "no message";
        }
    }

    private static String seconds(Optional<Duration> duration) {
        return duration.map(value -> value.toSeconds() + " s").orElse("an unknown time");
    }

    private static String gigabytes(long bytes) {
        return String.format(Locale.ROOT, "%.1f GB", bytes / 1024.0 / 1024 / 1024);
    }
}

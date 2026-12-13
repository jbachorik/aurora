package mediacenter.server;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Tracks played as one stream, each running into the next, as a DJ would:
 * the television has one player, so they are mixed here. When a mix starts
 * its order is chosen, each next track near in tempo and energy, from
 * another album where it can be, a little at random; tempos that go
 * together (the same, twice, three to two, four to three) are nudged
 * together over a long fade, others meet in a short one. The stream is
 * published whole, as HLS whose segments are the tracks, each made by
 * ffmpeg with a black picture when first asked for, and the next few ahead;
 * so it can be skipped through and sought in like a film.
 */
final class MusicMix {

    private static final Logger LOG = Logger.getLogger(MusicMix.class.getName());

    static final String FOLDER = "music-mix";

    /** How long a track fades into one whose tempo goes with it. */
    static final double LONG_FADE = 8;

    /** How long it fades into one whose tempo does not, so two beats clash only briefly. */
    static final double SHORT_FADE = 4;

    /** Tracks made ahead of the one asked for. */
    static final int AHEAD = 2;

    static final int MIXES_KEPT = 3;

    /** Most tracks in a mix. */
    static final int MOST_TRACKS = 60;

    private static final Duration MAKING_AT_MOST = Duration.ofMinutes(3);

    /** A track to mix: as the page names it, and its file. */
    record Track(String path, Path file) {
    }

    /**
     * A track as mixed: where in the stream it starts, from how far into
     * itself, its length, how long it plays in the stream, and how the next
     * fades in over its end.
     */
    record Part(Track track, double start, double offset, double length, double plays, double fade, double speed,
            Optional<Double> tempo) {
    }

    private final Path folder;
    private final Supplier<Optional<Path>> ffmpeg;
    private final TrackTempo tempos;
    private final Function<Path, Optional<Duration>> lengths;
    private final Map<String, Mix> mixes = new ConcurrentHashMap<>();
    private final Random random = new Random();
    private final Semaphore making = new Semaphore(2);

    MusicMix(Path folder, Supplier<Optional<Path>> ffmpeg, TrackTempo tempos,
            Function<Path, Optional<Duration>> lengths) {
        this.folder = folder;
        this.ffmpeg = ffmpeg;
        this.tempos = tempos;
        this.lengths = lengths;
    }

    /**
     * Plans a mix of the tracks and makes its first; its id, empty if it could not be.
     *
     * @param moods what a track's album was labelled with, where it was
     * @param found told how many of how many tracks' tempos are found, as they are
     */
    Optional<String> start(List<Track> tracks, Function<Track, Optional<SmartSoundtrack.Mood>> moods,
            BiConsumer<Integer, Integer> found) {
        if (tracks.isEmpty() || ffmpeg.get().isEmpty()) {
            return Optional.empty();
        }
        List<Track> chosen = new ArrayList<>(tracks);
        Collections.shuffle(chosen, random);
        chosen = chosen.subList(0, Math.min(MOST_TRACKS, chosen.size()));
        Map<Track, Optional<Double>> tempo = new ConcurrentHashMap<>();
        Map<Track, Double> length = new ConcurrentHashMap<>();
        AtomicInteger done = new AtomicInteger();
        int total = chosen.size();
        found.accept(0, total);
        // Each track's tempo and length, a few at a time: read once, kept for the next mix.
        try (ExecutorService pool = Executors.newFixedThreadPool(4, Thread.ofVirtual().factory())) {
            for (Track track : chosen) {
                pool.submit(() -> {
                    lengths.apply(track.file()).ifPresent(measured -> length.put(track, measured.toMillis() / 1000.0));
                    tempo.put(track, tempos.tempo(track.file()));
                    found.accept(done.incrementAndGet(), total);
                });
            }
        }
        tempos.save();
        List<Track> playable = chosen.stream().filter(track -> length.getOrDefault(track, 0.0) > 5).toList();
        if (playable.isEmpty()) {
            return Optional.empty();
        }
        List<Track> order = order(playable, track -> tempo.getOrDefault(track, Optional.empty()), moods, random);
        String id = UUID.randomUUID().toString().substring(0, 12);
        Mix mix = new Mix(id, folder.resolve(id), plan(order, length::get,
                track -> tempo.getOrDefault(track, Optional.empty())));
        try {
            Files.createDirectories(mix.directory);
        } catch (IOException e) {
            return Optional.empty();
        }
        tidy(id);
        mixes.put(id, mix);
        return mix.part(0).isPresent() ? Optional.of(id) : Optional.empty();
    }

    Optional<Mix> mix(String id) {
        return Optional.ofNullable(mixes.get(id));
    }

    /**
     * The order: each next track one of the few nearest the one before, from
     * another album where it can be, chosen among them at random. Nearest is
     * in tempo first; where the tempos do not go together, in mood above all,
     * so that a change of beat at least keeps the feeling.
     */
    static List<Track> order(List<Track> tracks, Function<Track, Optional<Double>> tempo,
            Function<Track, Optional<SmartSoundtrack.Mood>> moods, Random random) {
        List<Track> remaining = new ArrayList<>(tracks);
        List<Track> order = new ArrayList<>();
        Track current = remaining.remove(random.nextInt(remaining.size()));
        order.add(current);
        while (!remaining.isEmpty()) {
            Track before = current;
            Map<Track, Double> costs = new HashMap<>();
            for (Track candidate : remaining) {
                double cost = random.nextDouble() * 0.05;
                Optional<Double> mine = tempo.apply(before);
                Optional<Double> theirs = tempo.apply(candidate);
                double apart = mine.isPresent() && theirs.isPresent() ? TrackTempo.distance(mine.get(), theirs.get())
                        : 0.15;
                cost += apart;
                boolean clashing = mine.isEmpty() || theirs.isEmpty()
                        || !TrackTempo.together(mine.get(), theirs.get());
                cost += unlike(moods.apply(before), moods.apply(candidate)) * (clashing ? 0.5 : 0.25);
                if (album(candidate).equals(album(before))) {
                    cost += 0.2;
                }
                costs.put(candidate, cost);
            }
            remaining.sort(Comparator.comparingDouble(costs::get));
            current = remaining.remove(random.nextInt(Math.min(3, remaining.size())));
            order.add(current);
        }
        return order;
    }

    /**
     * How unlike two albums' moods and liveliness are, 0 for alike to 1 for
     * nothing shared and far apart; a half where either is not known.
     */
    static double unlike(Optional<SmartSoundtrack.Mood> one, Optional<SmartSoundtrack.Mood> other) {
        if (one.isEmpty() || other.isEmpty()) {
            return 0.5;
        }
        Set<String> all = new HashSet<>(one.get().moods());
        all.addAll(other.get().moods());
        long shared = one.get().moods().stream().filter(other.get().moods()::contains).count();
        double moodsApart = all.isEmpty() ? 0.5 : 1 - (double) shared / all.size();
        double energyApart = Math.abs(one.get().energy() - other.get().energy()) / 4.0;
        return 0.7 * moodsApart + 0.3 * energyApart;
    }

    /** Where each track starts in the stream and how it fades into the next. */
    static List<Part> plan(List<Track> order, Function<Track, Double> length,
            Function<Track, Optional<Double>> tempo) {
        List<Part> parts = new ArrayList<>();
        double start = 0;
        double offset = 0;
        for (int i = 0; i < order.size(); i++) {
            Track track = order.get(i);
            double full = length.apply(track);
            double fade = 0;
            double speed = 1;
            if (i + 1 < order.size()) {
                Optional<Double> mine = tempo.apply(track);
                Optional<Double> theirs = tempo.apply(order.get(i + 1));
                // Going together, near enough to be nudged into step: a long fade; else a short one.
                boolean together = mine.isPresent() && theirs.isPresent()
                        && TrackTempo.together(mine.get(), theirs.get());
                fade = together ? LONG_FADE : SHORT_FADE;
                speed = together ? TrackTempo.matching(mine.get(), theirs.get()) : 1;
                double nextLength = length.apply(order.get(i + 1));
                // Too short a track, here or next, for a fade over its end.
                if (full - offset < 3 * fade || nextLength < 3 * fade) {
                    fade = 0;
                    speed = 1;
                }
            }
            double plays = full - offset;
            parts.add(new Part(track, start, offset, full, plays, fade, speed, tempo.apply(track)));
            start += plays;
            offset = fade * speed;
        }
        return parts;
    }

    private static String album(Track track) {
        int slash = track.path().lastIndexOf('/');
        return slash < 0 ? "" : track.path().substring(0, slash);
    }

    /** The command making one track of the stream as MPEG-TS, faded into the head of the next where there is one. */
    static List<String> command(Path ffmpeg, Part part, Optional<Path> next, Path output) {
        List<String> command = new ArrayList<>(List.of(ffmpeg.toString(), "-v", "error", "-nostdin", "-y",
                "-f", "lavfi", "-i", "color=c=black:s=128x72:r=10",
                "-ss", seconds(part.offset()), "-i", part.track().file().toString()));
        String sound = "aresample=44100,aformat=sample_fmts=fltp:channel_layouts=stereo";
        if (next.isPresent() && part.fade() > 0) {
            command.addAll(List.of("-t", seconds(part.fade() * part.speed()), "-i", next.get().toString(),
                    "-filter_complex", "[1:a:0]" + sound + "[a];[2:a:0]" + sound
                            + (part.speed() != 1 ? ",atempo=" + String.format(Locale.ROOT, "%.4f", part.speed()) : "")
                            + "[b];[a][b]acrossfade=d=" + seconds(part.fade()) + ":c1=tri:c2=tri[out]"));
        } else {
            command.addAll(List.of("-filter_complex", "[1:a:0]" + sound + "[out]"));
        }
        command.addAll(List.of("-map", "0:v", "-map", "[out]", "-shortest",
                "-c:v", "libx264", "-preset", "ultrafast", "-tune", "stillimage", "-pix_fmt", "yuv420p",
                "-profile:v", "baseline", "-g", "20",
                "-c:a", "aac", "-b:a", "192k", "-ar", "44100", "-ac", "2",
                "-output_ts_offset", seconds(part.start()), "-f", "mpegts", output.toString()));
        return command;
    }

    private static String seconds(double value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }

    /** Gives up mixes past the few kept, those made longest ago, and their files. */
    private void tidy(String keep) {
        List<Path> folders = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            entries.forEach(folders::add);
        } catch (IOException e) {
            return;
        }
        folders.sort(Comparator.comparingLong(MusicMix::modified).reversed());
        int kept = 1;
        for (Path old : folders) {
            String name = old.getFileName().toString();
            if (!name.equals(keep) && ++kept > MIXES_KEPT) {
                mixes.remove(name);
                delete(old);
            }
        }
    }

    private static long modified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private static void delete(Path directory) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                Files.deleteIfExists(entry);
            }
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
            // Tried again with the next mix.
        }
    }

    /** One mix: its plan, and its tracks made as they are asked for. */
    final class Mix {

        final String id;
        final Path directory;
        private final List<Part> parts;
        private final Map<Integer, CompletableFuture<Optional<Path>>> made = new ConcurrentHashMap<>();

        Mix(String id, Path directory, List<Part> parts) {
            this.id = id;
            this.directory = directory;
            this.parts = List.copyOf(parts);
        }

        List<Part> parts() {
            return parts;
        }

        /** The whole stream: one segment a track, ended, so it can be sought in. */
        String playlist() {
            double longest = parts.stream().mapToDouble(Part::plays).max().orElse(1);
            StringBuilder text = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
                    .append("#EXT-X-TARGETDURATION:").append((int) Math.ceil(longest)).append('\n')
                    .append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n");
            for (int i = 0; i < parts.size(); i++) {
                text.append(String.format(Locale.ROOT, "#EXTINF:%.3f,%n", parts.get(i).plays()))
                        .append("p").append(i).append(".ts\n");
            }
            return text.append("#EXT-X-ENDLIST\n").toString();
        }

        /** A track's segment by its name, made now if it was not, and the next few set to be made. */
        Optional<Path> segment(String name) {
            if (!name.matches("p\\d{1,3}\\.ts")) {
                return Optional.empty();
            }
            int index = Integer.parseInt(name.substring(1, name.length() - 3));
            for (int ahead = 1; ahead <= AHEAD; ahead++) {
                prepare(index + ahead);
            }
            return part(index);
        }

        Optional<Path> part(int index) {
            if (index < 0 || index >= parts.size()) {
                return Optional.empty();
            }
            try {
                return prepare(index).get(MAKING_AT_MOST.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (Exception e) {
                return Optional.empty();
            }
        }

        private CompletableFuture<Optional<Path>> prepare(int index) {
            if (index < 0 || index >= parts.size()) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            return made.computeIfAbsent(index, key -> CompletableFuture.supplyAsync(() -> make(key),
                    runnable -> Thread.ofVirtual().name("mix-" + id + "-" + key).start(runnable)));
        }

        private Optional<Path> make(int index) {
            Path output = directory.resolve("p" + index + ".ts");
            if (Files.isRegularFile(output)) {
                return Optional.of(output);
            }
            Part part = parts.get(index);
            Optional<Path> next = index + 1 < parts.size() ? Optional.of(parts.get(index + 1).track().file())
                    : Optional.empty();
            Path partial = directory.resolve("p" + index + ".partial.ts");
            making.acquireUninterruptibly();
            try {
                Process process = new ProcessBuilder(command(ffmpeg.get().orElseThrow(), part, next, partial))
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                process.getOutputStream().close();
                if (!process.waitFor(MAKING_AT_MOST.toSeconds(), TimeUnit.SECONDS) || process.exitValue() != 0) {
                    process.destroyForcibly();
                    LOG.info(() -> "Could not mix " + part.track().file());
                    return Optional.empty();
                }
                Files.move(partial, output);
                return Optional.of(output);
            } catch (IOException e) {
                return Optional.empty();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } finally {
                making.release();
            }
        }
    }
}

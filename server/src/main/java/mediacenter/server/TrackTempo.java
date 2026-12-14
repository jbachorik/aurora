package mediacenter.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;

/**
 * How fast a track is, in beats a minute: a minute of it from its first
 * half-minute on, decoded by ffmpeg to a low rate, and the period at which
 * its loudness rises most regularly. From the same minute, how loud it is
 * and how busy, how strongly its sound keeps changing: together its
 * energy, measured rather than guessed. Found once a track and kept in the
 * state folder.
 */
final class TrackTempo {

    private static final Logger LOG = Logger.getLogger(TrackTempo.class.getName());

    static final String FILE = "music-tempo.json";
    static final String SOUND_FILE = "music-sound.json";

    /** How loud a track is, in decibels below full scale, and how busy, its loudness rising per second. */
    record Sound(double loudness, double busy) {
    }

    static final int RATE = 11025;
    static final int HOP = 256;
    static final double SLOWEST = 60;
    static final double FASTEST = 200;

    /** Tempos are most often near this; a beat twice or half as fast is less likely. */
    static final double USUAL = 120;

    private static final Duration DECODING_AT_MOST = Duration.ofSeconds(60);

    private final Path file;
    private final Path soundFile;
    private final Supplier<Optional<Path>> ffmpeg;
    private final Map<String, Double> tempos = new ConcurrentHashMap<>();
    private final Map<String, Sound> sounds = new ConcurrentHashMap<>();
    private int unsaved;
    /** Every loudness and busyness measured, in order, for telling where a track falls among them. */
    private double[] loudnesses = new double[0];
    private double[] busynesses = new double[0];

    TrackTempo(Path stateDirectory, Supplier<Optional<Path>> ffmpeg) {
        this.file = stateDirectory.resolve(FILE);
        this.soundFile = stateDirectory.resolve(SOUND_FILE);
        this.ffmpeg = ffmpeg;
        read();
        readSounds();
    }

    /** Whether the track's tempo and sound were both found before, or tried. */
    boolean measured(Path track) {
        Optional<String> key = key(track);
        return key.isPresent() && tempos.containsKey(key.get()) && sounds.containsKey(key.get());
    }

    /** How loud and busy the track was measured to be, if it was. */
    Optional<Sound> sound(Path track) {
        return key(track).map(sounds::get).filter(sound -> !Double.isNaN(sound.loudness()));
    }

    /**
     * The track's energy as measured, 1 (quiet and still) to 5 (loud and
     * busy): where its loudness and busyness fall among all the tracks
     * measured. Empty until enough are measured to tell.
     */
    Optional<Integer> energy(Path track) {
        Optional<Sound> sound = sound(track);
        if (sound.isEmpty()) {
            return Optional.empty();
        }
        double[] loud;
        double[] busy;
        synchronized (this) {
            if (loudnesses.length != sounds.size()) {
                loudnesses = sounds.values().stream().mapToDouble(Sound::loudness).filter(v -> !Double.isNaN(v))
                        .sorted().toArray();
                busynesses = sounds.values().stream().mapToDouble(Sound::busy).filter(v -> !Double.isNaN(v))
                        .sorted().toArray();
            }
            loud = loudnesses;
            busy = busynesses;
        }
        if (loud.length < 30) {
            return Optional.empty();
        }
        double share = (rank(loud, sound.get().loudness()) + rank(busy, sound.get().busy())) / 2;
        return Optional.of(1 + (int) Math.min(4, Math.floor(share * 5)));
    }

    /** Where a value falls among sorted values, 0 to 1. */
    static double rank(double[] sorted, double value) {
        int below = Arrays.binarySearch(sorted, value);
        int at = below >= 0 ? below : -below - 1;
        return sorted.length <= 1 ? 0.5 : (double) at / (sorted.length - 1);
    }

    /** The tempo found before, if it was. */
    Optional<Double> known(Path track) {
        return key(track).map(tempos::get);
    }

    /** The tempo, found now if it was not before; empty when it cannot be. */
    Optional<Double> tempo(Path track) {
        Optional<String> key = key(track);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        Double kept = tempos.get(key.get());
        if (kept != null) {
            return kept > 0 ? Optional.of(kept) : Optional.empty();
        }
        return measure(track);
    }

    /**
     * Decodes the track once and keeps its tempo and sound; its tempo,
     * empty when it cannot be told.
     */
    Optional<Double> measure(Path track) {
        Optional<String> key = key(track);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        Optional<short[]> samples = decode(track);
        Optional<Double> found = samples.flatMap(TrackTempo::estimate);
        tempos.put(key.get(), found.orElse(0.0));
        sounds.put(key.get(), samples.flatMap(TrackTempo::soundOf).orElse(new Sound(Double.NaN, Double.NaN)));
        boolean due;
        synchronized (this) {
            due = ++unsaved >= 10;
        }
        if (due) {
            save();
        }
        return found;
    }

    private Optional<short[]> decode(Path track) {
        Optional<Path> tool = ffmpeg.get();
        if (tool.isEmpty()) {
            return Optional.empty();
        }
        try {
            Process process = new ProcessBuilder(List.of(tool.get().toString(), "-v", "error", "-nostdin",
                    "-ss", "30", "-t", "60", "-i", track.toString(), "-vn", "-ac", "1", "-ar", String.valueOf(RATE),
                    "-f", "s16le", "pipe:1")).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            process.getOutputStream().close();
            CompletableFuture<byte[]> output = CompletableFuture.supplyAsync(() -> {
                try (InputStream stream = process.getInputStream()) {
                    return stream.readAllBytes();
                } catch (IOException e) {
                    return new byte[0];
                }
            }, runnable -> Thread.ofVirtual().start(runnable));
            if (!process.waitFor(DECODING_AT_MOST.toSeconds(), TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return Optional.empty();
            }
            byte[] bytes = output.get(5, TimeUnit.SECONDS);
            if (bytes.length < RATE * 2 * 10) {
                // Under ten seconds after the first half-minute: too short to tell, or shorter than that.
                return Optional.empty();
            }
            short[] samples = new short[bytes.length / 2];
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
            return Optional.of(samples);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * The tempo of mono samples at {@link #RATE}: where the loudness rises,
     * frame by frame, and the lag at which that repeats most, leaning to
     * {@link #USUAL}. Static and pure, for testing.
     */
    static Optional<Double> estimate(short[] samples) {
        int frames = samples.length / HOP - 1;
        if (frames < 200) {
            return Optional.empty();
        }
        double[] onset = new double[frames];
        double previous = 0;
        for (int f = 0; f < frames; f++) {
            double energy = 0;
            for (int i = f * HOP; i < f * HOP + 2 * HOP && i < samples.length; i++) {
                energy += (double) samples[i] * samples[i];
            }
            double level = Math.log1p(energy / (2 * HOP));
            onset[f] = Math.max(0, level - previous);
            previous = level;
        }
        double mean = 0;
        for (double value : onset) {
            mean += value;
        }
        mean /= frames;
        for (int f = 0; f < frames; f++) {
            onset[f] -= mean;
        }
        double framesPerSecond = (double) RATE / HOP;
        int shortest = (int) Math.floor(60 * framesPerSecond / FASTEST);
        int longest = (int) Math.ceil(60 * framesPerSecond / SLOWEST);
        double best = Double.NEGATIVE_INFINITY;
        int bestLag = -1;
        double total = 0;
        int counted = 0;
        for (int lag = shortest; lag <= longest; lag++) {
            double sum = 0;
            for (int f = lag; f < frames; f++) {
                sum += onset[f] * onset[f - lag];
            }
            double correlation = sum / (frames - lag);
            double bpm = 60 * framesPerSecond / lag;
            double octaves = Math.log(bpm / USUAL) / Math.log(2);
            double weighted = correlation * Math.exp(-0.5 * octaves * octaves / 0.6);
            total += Math.max(0, correlation);
            counted++;
            if (weighted > best) {
                best = weighted;
                bestLag = lag;
            }
        }
        if (bestLag < 0 || best <= 0 || best < 1.5 * total / counted * 0.5) {
            return Optional.empty();
        }
        // Between the lags either side, where the peak most likely is.
        double lag = bestLag;
        if (bestLag > shortest && bestLag < longest) {
            double left = correlationAt(onset, bestLag - 1);
            double middle = correlationAt(onset, bestLag);
            double right = correlationAt(onset, bestLag + 1);
            double curve = left - 2 * middle + right;
            if (curve < 0) {
                lag += 0.5 * (left - right) / curve;
            }
        }
        return Optional.of(Math.round(60 * framesPerSecond / lag * 2) / 2.0);
    }

    /**
     * How loud mono samples are, in decibels below full scale, and how busy,
     * the loudness rising per second, frame by frame. Static and pure, for
     * testing.
     */
    static Optional<Sound> soundOf(short[] samples) {
        int frames = samples.length / HOP - 1;
        if (frames < 200) {
            return Optional.empty();
        }
        double total = 0;
        for (short sample : samples) {
            total += (double) sample * sample;
        }
        double rms = Math.sqrt(total / samples.length) / Short.MAX_VALUE;
        double loudness = 20 * Math.log10(Math.max(rms, 1e-6));
        double rising = 0;
        double previous = 0;
        for (int f = 0; f < frames; f++) {
            double energy = 0;
            for (int i = f * HOP; i < f * HOP + HOP; i++) {
                energy += (double) samples[i] * samples[i];
            }
            double level = Math.log1p(energy / HOP);
            if (f > 0) {
                rising += Math.max(0, level - previous);
            }
            previous = level;
        }
        double seconds = (double) samples.length / RATE;
        return Optional.of(new Sound(loudness, rising / seconds));
    }

    private static double correlationAt(double[] onset, int lag) {
        double sum = 0;
        for (int f = lag; f < onset.length; f++) {
            sum += onset[f] * onset[f - lag];
        }
        return sum / (onset.length - lag);
    }

    /**
     * Tempos heard as going together: the same, twice or half as fast, and the
     * shifts of gear between, three beats to two and four to three; each with
     * how much less it is liked than the same tempo.
     */
    static final double[][] RELATIONS = {
        {1, 0}, {2, 0.02}, {0.5, 0.02}, {1.5, 0.06}, {2.0 / 3, 0.06}, {4.0 / 3, 0.09}, {0.75, 0.09}};

    /** How far two tempos are from going together, as a share, by the relation nearest. 0 when the same. */
    static double distance(double one, double other) {
        double best = Double.MAX_VALUE;
        for (double[] relation : RELATIONS) {
            best = Math.min(best, Math.abs(Math.log(one / (other * relation[0]))) + relation[1]);
        }
        return best;
    }

    /** Most a track is sped up or slowed to go with the one before. */
    static final double MOST_NUDGE = 0.08;

    /** Whether two tempos go together: one of the relations is within a nudge of them. */
    static boolean together(double before, double following) {
        for (double[] relation : RELATIONS) {
            if (Math.abs(Math.log(before / (following * relation[0]))) <= Math.log(1 + MOST_NUDGE)) {
                return true;
            }
        }
        return false;
    }

    /**
     * How much to speed up the one that follows so that it goes with the one
     * before, by the relation nearest, within a little; 1 for none.
     */
    static double matching(double before, double following) {
        double best = 1;
        double nearest = Double.MAX_VALUE;
        for (double[] relation : RELATIONS) {
            double ratio = before / (following * relation[0]);
            double cost = Math.abs(Math.log(ratio)) + relation[1];
            if (cost < nearest) {
                nearest = cost;
                best = ratio;
            }
        }
        return Math.abs(Math.log(best)) <= Math.log(1 + MOST_NUDGE) ? best : 1;
    }

    synchronized void save() {
        unsaved = 0;
        saveSounds();
        Map<String, JsonValue> members = new LinkedHashMap<>();
        tempos.forEach((key, bpm) -> members.put(key, new JsonNumber(bpm)));
        try {
            Files.createDirectories(file.getParent());
            Path partial = file.resolveSibling(FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the tracks' tempos in " + file + ": " + e.getMessage());
        }
    }

    private void read() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)).members().forEach((key, value) -> {
                if (value instanceof JsonNumber(double bpm)) {
                    tempos.put(key, bpm);
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not read the tracks' tempos in " + file);
        }
    }

    private void saveSounds() {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        sounds.forEach((key, sound) -> members.put(key, Double.isNaN(sound.loudness())
                ? new JsonNumber(0)
                : new JsonArray(List.of(new JsonNumber(round(sound.loudness())), new JsonNumber(round(sound.busy()))))));
        try {
            Files.createDirectories(soundFile.getParent());
            Path partial = soundFile.resolveSibling(SOUND_FILE + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, soundFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the tracks' sound in " + soundFile + ": " + e.getMessage());
        }
    }

    private static double round(double value) {
        return Math.round(value * 100) / 100.0;
    }

    private void readSounds() {
        if (!Files.isRegularFile(soundFile)) {
            return;
        }
        try {
            Json.parseObject(Files.readString(soundFile, StandardCharsets.UTF_8)).members().forEach((key, value) -> {
                if (value instanceof JsonArray(List<JsonValue> pair) && pair.size() == 2
                        && pair.get(0) instanceof JsonNumber(double loudness)
                        && pair.get(1) instanceof JsonNumber(double busy)) {
                    sounds.put(key, new Sound(loudness, busy));
                } else if (value instanceof JsonNumber) {
                    sounds.put(key, new Sound(Double.NaN, Double.NaN));
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not read the tracks' sound in " + soundFile);
        }
    }

    private static Optional<String> key(Path track) {
        try {
            return Optional.of(track.toAbsolutePath().normalize() + "|" + Files.size(track) + "|"
                    + Files.getLastModifiedTime(track).toMillis());
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}

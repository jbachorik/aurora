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
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;

/**
 * How fast a track is, in beats a minute: a minute of it from its first
 * half-minute on, decoded by ffmpeg to a low rate, and the period at which
 * its loudness rises most regularly. Found once a track and kept in the
 * state folder.
 */
final class TrackTempo {

    private static final Logger LOG = Logger.getLogger(TrackTempo.class.getName());

    static final String FILE = "music-tempo.json";

    static final int RATE = 11025;
    static final int HOP = 256;
    static final double SLOWEST = 60;
    static final double FASTEST = 200;

    /** Tempos are most often near this; a beat twice or half as fast is less likely. */
    static final double USUAL = 120;

    private static final Duration DECODING_AT_MOST = Duration.ofSeconds(60);

    private final Path file;
    private final Supplier<Optional<Path>> ffmpeg;
    private final Map<String, Double> tempos = new ConcurrentHashMap<>();
    private int unsaved;

    TrackTempo(Path stateDirectory, Supplier<Optional<Path>> ffmpeg) {
        this.file = stateDirectory.resolve(FILE);
        this.ffmpeg = ffmpeg;
        read();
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
        Optional<Double> found = decode(track).flatMap(TrackTempo::estimate);
        tempos.put(key.get(), found.orElse(0.0));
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

    private static Optional<String> key(Path track) {
        try {
            return Optional.of(track.toAbsolutePath().normalize() + "|" + Files.size(track) + "|"
                    + Files.getLastModifiedTime(track).toMillis());
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}

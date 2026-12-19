package mediacenter.convert;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Runs a {@link ConversionPlan} and decides whether what came out is the film.
 *
 * <p>The plan's own command is tried first. Its output is accepted when ffmpeg
 * reported success <em>and</em> the result runs as long as the source, to
 * within two seconds or one percent — an encode that stops early exits cleanly
 * often enough that the exit code alone proves nothing.
 *
 * <p>When that fails the tolerant command is tried: errors in the source are
 * skipped rather than fatal. Its output is accepted when at least 85 % of the
 * running time survived, and marked partial when that is less than all of it.
 *
 * <p>The source handed in is expected to be a local copy. Encoding straight
 * from a network share stalls, and a stall looks to ffmpeg exactly like a
 * damaged file.
 */
public final class Converter {

    private static final Logger LOG = Logger.getLogger(Converter.class.getName());

    /** The share of the running time a damaged source must still yield. */
    public static final double MINIMUM_PARTIAL_FRACTION = 0.85;

    /** The external tools, behind an interface so tests need neither of them. */
    public interface Tools {

        /** What ffprobe says about a file. */
        MediaProbe probe(Path file) throws IOException;

        /**
         * Runs a command to completion.
         *
         * @param directory the folder it runs in
         * @param log       where its output is written
         * @return the exit code, or empty when it ran past the timeout and was stopped
         */
        Optional<Integer> run(List<String> command, Path directory, Duration timeout, Path log) throws IOException;
    }

    /**
     * @param output  the converted file, in the work directory
     * @param plan    the plan that produced it
     * @param partial whether part of the running time is missing
     */
    public record Result(Path output, ConversionPlan plan, boolean partial, Optional<Duration> duration) {
    }

    /** A conversion that produced nothing usable; the message says why. */
    public static final class ConversionException extends Exception {

        private static final long serialVersionUID = 1L;

        public ConversionException(String message) {
            super(message);
        }
    }

    private final Tools tools;
    private final Path ffmpeg;
    private final Duration timeout;

    public Converter(Tools tools, Path ffmpeg, Duration timeout) {
        this.tools = tools;
        this.ffmpeg = ffmpeg;
        this.timeout = timeout;
    }

    /**
     * @param source      the local copy to convert
     * @param sourceProbe what ffprobe said about it
     * @param output      where to write the result; overwritten if present
     */
    public Result convert(Path source, MediaProbe sourceProbe, Path output) throws ConversionException {
        if (!sourceProbe.hasVideo()) {
            throw new ConversionException("the file has no video stream");
        }
        ConversionPlan plan = ConversionPlan.forSource(sourceProbe);
        String firstFailure = attempt(plan, source, output);
        if (firstFailure == null) {
            Optional<Duration> duration = durationOf(output);
            if (sameDuration(sourceProbe.duration(), duration)) {
                return new Result(output, plan, false, duration);
            }
            firstFailure = "the output runs " + seconds(duration) + " where the source runs "
                    + seconds(sourceProbe.duration());
        }
        String first = firstFailure;
        LOG.log(Level.INFO, () -> plan.kind() + " of " + source.getFileName() + " failed (" + first
                + "); trying the tolerant conversion");

        ConversionPlan tolerant = plan.tolerant();
        String secondFailure = attempt(tolerant, source, output);
        if (secondFailure != null) {
            throw new ConversionException(first + "; tolerant conversion: " + secondFailure);
        }
        Optional<Duration> duration = durationOf(output);
        if (sameDuration(sourceProbe.duration(), duration)) {
            return new Result(output, tolerant, false, duration);
        }
        if (fraction(sourceProbe.duration(), duration) >= MINIMUM_PARTIAL_FRACTION) {
            return new Result(output, tolerant, true, duration);
        }
        throw new ConversionException(first + "; tolerant conversion kept only " + seconds(duration)
                + " of " + seconds(sourceProbe.duration()));
    }

    /** @return null on success, otherwise what went wrong */
    private String attempt(ConversionPlan plan, Path source, Path output) {
        Path log = output.resolveSibling(output.getFileName() + "." + plan.kind().name().toLowerCase() + ".log");
        try {
            Files.deleteIfExists(output);
            Optional<Integer> exit = tools.run(plan.command(ffmpeg, source, output), output.getParent(), timeout, log);
            if (exit.isEmpty()) {
                return "ffmpeg ran past " + timeout.toMinutes() + " minutes and was stopped";
            }
            if (exit.get() != 0) {
                return "ffmpeg exited with " + exit.get() + lastLine(log);
            }
            if (!Files.isRegularFile(output) || Files.size(output) == 0) {
                return "ffmpeg wrote nothing";
            }
            return null;
        } catch (IOException e) {
            return "ffmpeg could not be run: " + e.getMessage();
        }
    }

    private Optional<Duration> durationOf(Path output) {
        try {
            return tools.probe(output).duration();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * Within three seconds or a thousandth, whichever is more: three seconds
     * for an episode, seven for a two-hour film. A conversion that is right
     * keeps the length to a fraction of a second; one percent let an episode
     * lose its closing credits and still replace its original. A source of
     * unknown length cannot disagree.
     */
    public static boolean sameDuration(Optional<Duration> source, Optional<Duration> output) {
        if (output.isEmpty()) {
            return false;
        }
        if (source.isEmpty()) {
            return true;
        }
        long allowed = Math.max(3_000, source.get().toMillis() / 1000);
        return Math.abs(source.get().toMillis() - output.get().toMillis()) <= allowed;
    }

    public static double fraction(Optional<Duration> source, Optional<Duration> output) {
        if (source.isEmpty() || output.isEmpty() || source.get().isZero()) {
            return 0;
        }
        return (double) output.get().toMillis() / source.get().toMillis();
    }

    private static String seconds(Optional<Duration> duration) {
        return duration.map(value -> value.toSeconds() + " s").orElse("an unknown time");
    }

    private static String lastLine(Path log) {
        try {
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8).stream()
                    .filter(line -> !line.isBlank())
                    .toList();
            return lines.isEmpty() ? "" : ": " + lines.getLast().trim();
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }
}

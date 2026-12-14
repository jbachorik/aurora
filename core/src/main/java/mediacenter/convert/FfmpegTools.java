package mediacenter.convert;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import mediacenter.json.JsonException;

/** The real ffprobe and ffmpeg, started as processes with plain argument lists. */
public final class FfmpegTools implements Converter.Tools {

    /** Reading a header takes a moment; this is for a share that has stopped answering. */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(90);

    private final Path ffprobe;

    public FfmpegTools(Path ffprobe) {
        this.ffprobe = ffprobe;
    }

    @Override
    public MediaProbe probe(Path file) throws IOException {
        Path output = Files.createTempFile("aurora-ffprobe", ".json");
        try {
            Process process = new ProcessBuilder(List.of(
                    ffprobe.toString(), "-v", "error", "-print_format", "json",
                    "-show_format", "-show_streams", file.toString()))
                    .redirectOutput(output.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!finished(process, PROBE_TIMEOUT)) {
                throw new IOException("ffprobe did not answer for " + file);
            }
            if (process.exitValue() != 0) {
                throw new IOException("ffprobe could not read " + file);
            }
            return MediaProbe.parse(Files.readString(output, StandardCharsets.UTF_8));
        } catch (JsonException e) {
            throw new IOException("ffprobe's answer for " + file + " could not be understood", e);
        } finally {
            Files.deleteIfExists(output);
        }
    }

    @Override
    public Optional<Integer> run(List<String> command, Path directory, Duration timeout, Path log)
            throws IOException {
        Process process = new ProcessBuilder(command)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        return finished(process, timeout) ? Optional.of(process.exitValue()) : Optional.empty();
    }

    /** Waits for a process this class started, and stops it — and only it — when it overruns. */
    private static boolean finished(Process process, Duration timeout) throws IOException {
        try {
            if (process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                return true;
            }
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
            return false;
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for " + process.info().command().orElse("a process"));
        }
    }
}

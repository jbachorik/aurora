package mediacenter.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import mediacenter.scrape.VisionAnimationCheck;

/**
 * Stills from the middle of a video, taken by ffmpeg and read from its
 * output: nothing is written, and the video is only read where it is cut.
 */
final class FrameGrabber implements VisionAnimationCheck.FrameSource {

    /** Where the stills are taken: around the middle, clear of intros and credits. */
    static final double FIRST = 0.4;
    static final double LAST = 0.6;

    private static final Duration TIMEOUT = Duration.ofSeconds(45);

    private final Supplier<Optional<Path>> ffmpeg;
    private final Function<Path, Optional<Duration>> durations;

    FrameGrabber(Supplier<Optional<Path>> ffmpeg, Function<Path, Optional<Duration>> durations) {
        this.ffmpeg = ffmpeg;
        this.durations = durations;
    }

    @Override
    public List<byte[]> frames(Path video, int count) {
        Optional<Path> tool = ffmpeg.get();
        Optional<Duration> length = durations.apply(video);
        if (tool.isEmpty() || length.isEmpty() || length.get().isZero() || count < 1) {
            return List.of();
        }
        List<byte[]> frames = new ArrayList<>();
        for (double at : positions(count)) {
            grab(tool.get(), video, length.get().toMillis() * at / 1000.0).ifPresent(frames::add);
        }
        return frames;
    }

    /** Where in the video, as fractions of its length, {@code count} stills are taken. */
    static List<Double> positions(int count) {
        if (count == 1) {
            return List.of((FIRST + LAST) / 2);
        }
        List<Double> positions = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            positions.add(FIRST + (LAST - FIRST) * i / (count - 1));
        }
        return positions;
    }

    private static Optional<byte[]> grab(Path ffmpeg, Path video, double seconds) {
        ProcessBuilder command = new ProcessBuilder(ffmpeg.toString(), "-v", "error", "-nostdin",
                "-ss", String.format(Locale.ROOT, "%.1f", seconds), "-i", video.toString(),
                "-frames:v", "1", "-vf", "scale=640:-2", "-q:v", "4", "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1")
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process;
        try {
            process = command.start();
            process.getOutputStream().close();
        } catch (IOException e) {
            return Optional.empty();
        }
        CompletableFuture<byte[]> output = CompletableFuture.supplyAsync(() -> {
            try (InputStream stream = process.getInputStream()) {
                return stream.readAllBytes();
            } catch (IOException e) {
                return new byte[0];
            }
        }, runnable -> Thread.ofVirtual().start(runnable));
        try {
            if (!process.waitFor(TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return Optional.empty();
            }
            byte[] picture = output.get(5, TimeUnit.SECONDS);
            return process.exitValue() == 0 && picture.length > 0 ? Optional.of(picture) : Optional.empty();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            process.destroyForcibly();
            return Optional.empty();
        }
    }
}

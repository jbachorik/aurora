package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Music made into video for the television: the track's sound with a still
 * black picture. Samsung's televisions keep their screen saver off only
 * while a video with sound plays, and have one player, which a second video
 * playing beside the music would take from it. Each is made once with
 * ffmpeg, in a few seconds, and kept in the state folder, the oldest given
 * up past a size.
 */
final class MusicVideos {

    private static final Logger LOG = Logger.getLogger(MusicVideos.class.getName());

    static final String FOLDER = "music-video";

    /** How much is kept; the least lately played are given up past it. */
    static final long MOST_BYTES = 500L * 1024 * 1024;

    static final Duration MAKING_AT_MOST = Duration.ofMinutes(3);

    /** Made at once: one playing and the next being readied. */
    private static final int AT_ONCE = 2;

    private final Path folder;
    private final Supplier<Optional<Path>> ffmpeg;
    private final Map<String, CompletableFuture<Optional<Path>>> making = new ConcurrentHashMap<>();
    private final Semaphore turns = new Semaphore(AT_ONCE);

    MusicVideos(Path folder, Supplier<Optional<Path>> ffmpeg) {
        this.folder = folder;
        this.ffmpeg = ffmpeg;
    }

    /** The track as video, made now if it was not before; empty when it cannot be. */
    Optional<Path> video(Path track) {
        Optional<Path> kept = kept(track);
        if (kept.isPresent()) {
            return kept;
        }
        try {
            return start(track).get(MAKING_AT_MOST.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Sets the track to be made into video, in the background, unless it is already. */
    void prepare(Path track) {
        if (kept(track).isEmpty()) {
            start(track);
        }
    }

    private Optional<Path> kept(Path track) {
        Path file = fileFor(track);
        if (file == null || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            // Played now: the last to be given up.
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException ignored) {
            // Kept all the same.
        }
        return Optional.of(file);
    }

    private CompletableFuture<Optional<Path>> start(Path track) {
        Path file = fileFor(track);
        if (file == null) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return making.computeIfAbsent(file.getFileName().toString(), key -> CompletableFuture.supplyAsync(() -> {
            turns.acquireUninterruptibly();
            try {
                return make(track, file);
            } finally {
                turns.release();
                making.remove(key);
            }
        }, runnable -> Thread.ofVirtual().name("music-video").start(runnable)));
    }

    private Optional<Path> make(Path track, Path file) {
        if (Files.isRegularFile(file)) {
            return Optional.of(file);
        }
        Optional<Path> tool = ffmpeg.get();
        if (tool.isEmpty()) {
            return Optional.empty();
        }
        Path partial = file.resolveSibling(file.getFileName() + ".partial.mp4");
        try {
            Files.createDirectories(folder);
            Process process = new ProcessBuilder(command(tool.get(), track, partial))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            process.getOutputStream().close();
            if (!process.waitFor(MAKING_AT_MOST.toSeconds(), TimeUnit.SECONDS)) {
                process.destroyForcibly();
                LOG.info(() -> "Making video of " + track + " took too long");
                return Optional.empty();
            }
            if (process.exitValue() != 0 || !Files.isRegularFile(partial) || Files.size(partial) == 0) {
                LOG.info(() -> "ffmpeg could not make video of " + track);
                return Optional.empty();
            }
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
            tidy();
            return Optional.of(file);
        } catch (IOException e) {
            LOG.info(() -> "Could not make video of " + track + ": " + e.getMessage());
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } finally {
            try {
                Files.deleteIfExists(partial);
            } catch (IOException ignored) {
                // Tidied with the rest later.
            }
        }
    }

    /** The sound, as AAC, with a small black picture twice a second: little to make, little to keep. */
    static List<String> command(Path ffmpeg, Path track, Path output) {
        return List.of(ffmpeg.toString(), "-v", "error", "-nostdin", "-y",
                "-f", "lavfi", "-i", "color=c=black:s=128x72:r=2",
                "-i", track.toString(),
                "-map", "0:v", "-map", "1:a:0", "-shortest",
                "-c:v", "libx264", "-preset", "ultrafast", "-tune", "stillimage", "-pix_fmt", "yuv420p",
                "-profile:v", "baseline", "-g", "4",
                "-c:a", "aac", "-b:a", "192k", "-ac", "2",
                "-movflags", "+faststart", "-f", "mp4", output.toString());
    }

    /** The least lately played given up while there is more than the most kept. */
    private void tidy() throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder, "*.mp4")) {
            entries.forEach(files::add);
        }
        files.removeIf(path -> path.getFileName().toString().endsWith(".partial.mp4"));
        files.sort(Comparator.comparing(MusicVideos::modified).reversed());
        long total = 0;
        for (Path file : files) {
            total += Files.size(file);
            if (total > MOST_BYTES) {
                Files.deleteIfExists(file);
            }
        }
    }

    private static FileTime modified(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }

    /** The video's file: named by the track's path, size and time, so a changed track is made again. */
    private Path fileFor(Path track) {
        try {
            String key = track.toAbsolutePath().normalize() + "|" + Files.size(track) + "|"
                    + Files.getLastModifiedTime(track).toMillis();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return folder.resolve(HexFormat.of().formatHex(digest, 0, 12) + ".mp4");
        } catch (IOException | NoSuchAlgorithmException e) {
            return null;
        }
    }
}

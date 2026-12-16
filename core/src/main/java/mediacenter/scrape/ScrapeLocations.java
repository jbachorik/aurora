package mediacenter.scrape;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import mediacenter.media.ArtworkResolver;
import mediacenter.media.VideoFiles;

/**
 * Where what scraping learns is kept: beside the media, as the media center
 * always has, or in a folder of its own, leaving the media untouched.
 *
 * <p>A subject is what was identified: a title's folder, or one video of a
 * folder several films share.
 */
public sealed interface ScrapeLocations {

    /** The metadata file of a title's folder. */
    Path metadataFile(Path folder, String fileName);

    /** The metadata file of one video sharing its folder with other films. */
    Path sidecarFile(Path videoFile, String fileName);

    /** Where a folder's poster goes, or empty when it shows a cover already. */
    Optional<Path> posterTarget(Path folder, String extension);

    /** Where one video's own poster goes, or empty when it has one already. */
    Optional<Path> videoPosterTarget(Path videoFile, String extension);

    /** Called before a subject's metadata is written, to make room for it. */
    default void prepare(Path subject) {
    }

    /**
     * Removes the poster fetched for a subject whose identification was
     * wrong. Beside the media a poster cannot be told from the owner's own,
     * so only posters kept apart are removed.
     */
    default void forgetPoster(Path subject) {
    }

    /** Beside the media: {@code aurora-series.json} and {@code poster.jpg} in the title's folder. */
    static ScrapeLocations besideMedia() {
        return BesideMedia.INSTANCE;
    }

    /**
     * In a folder of their own, one small folder per subject, so that the
     * media itself is only ever read.
     */
    static InFolder inFolder(Path base) {
        return new InFolder(base);
    }

    /** The media center's own way: everything in the title's folder. */
    final class BesideMedia implements ScrapeLocations {

        private static final BesideMedia INSTANCE = new BesideMedia();

        private BesideMedia() {
        }

        @Override
        public Path metadataFile(Path folder, String fileName) {
            return folder.resolve(fileName);
        }

        @Override
        public Path sidecarFile(Path videoFile, String fileName) {
            return videoFile.resolveSibling(baseName(videoFile) + "." + fileName);
        }

        @Override
        public Optional<Path> posterTarget(Path folder, String extension) {
            if (ArtworkResolver.selectCover(fileNames(folder)).isPresent()) {
                return Optional.empty();
            }
            return Optional.of(folder.resolve("poster." + extension));
        }

        @Override
        public Optional<Path> videoPosterTarget(Path videoFile, String extension) {
            Path folder = videoFile.getParent();
            if (folder == null || ArtworkResolver.selectSidecar(baseName(videoFile), fileNames(folder)).isPresent()) {
                return Optional.empty();
            }
            return Optional.of(folder.resolve(baseName(videoFile) + "." + extension));
        }
    }

    /**
     * One folder per subject under a base folder, named after a digest of the
     * subject's path; a {@code subject.txt} in each says, for a person
     * looking, which title it belongs to.
     */
    final class InFolder implements ScrapeLocations {

        private static final String POSTER = "poster.";
        private static final String SUBJECT_FILE = "subject.txt";

        private final Path base;

        private InFolder(Path base) {
            this.base = base;
        }

        @Override
        public Path metadataFile(Path folder, String fileName) {
            return folderFor(folder, false).resolve(fileName);
        }

        @Override
        public Path sidecarFile(Path videoFile, String fileName) {
            return folderFor(videoFile, false).resolve(fileName);
        }

        @Override
        public void prepare(Path subject) {
            folderFor(subject, true);
        }

        @Override
        public Optional<Path> posterTarget(Path folder, String extension) {
            // A cover the media already shows wins, as beside the media.
            if (ArtworkResolver.selectCover(fileNames(folder)).isPresent() || poster(folder).isPresent()) {
                return Optional.empty();
            }
            return Optional.of(folderFor(folder).resolve(POSTER + extension));
        }

        @Override
        public Optional<Path> videoPosterTarget(Path videoFile, String extension) {
            Path folder = videoFile.getParent();
            if (folder == null || poster(videoFile).isPresent()
                    || ArtworkResolver.selectSidecar(baseName(videoFile), fileNames(folder)).isPresent()) {
                return Optional.empty();
            }
            return Optional.of(folderFor(videoFile).resolve(POSTER + extension));
        }

        @Override
        public void forgetPoster(Path subject) {
            poster(subject).ifPresent(poster -> {
                try {
                    Files.deleteIfExists(poster);
                } catch (IOException e) {
                    // Left behind it shows a wrong picture, which the next
                    // identification replaces; nothing worse.
                }
            });
        }

        /** The poster scraping fetched for a subject, if it fetched one. */
        public Optional<Path> poster(Path subject) {
            Path folder = folderFor(subject, false);
            for (String extension : List.of("jpg", "png")) {
                Path candidate = folder.resolve(POSTER + extension);
                if (Files.isRegularFile(candidate)) {
                    return Optional.of(candidate);
                }
            }
            return Optional.empty();
        }

        private Path folderFor(Path subject) {
            return folderFor(subject, true);
        }

        private Path folderFor(Path subject, boolean create) {
            String key = subject.toAbsolutePath().normalize().toString();
            // Windows and shares do not tell "Movies" from "movies".
            Path folder = base.resolve(digest(key.toLowerCase(Locale.ROOT)));
            if (create && !Files.isDirectory(folder)) {
                try {
                    Files.createDirectories(folder);
                    Files.writeString(folder.resolve(SUBJECT_FILE), key + System.lineSeparator(),
                            StandardCharsets.UTF_8);
                } catch (IOException e) {
                    // The write that needs the folder reports it.
                }
            }
            return folder;
        }

        private static String digest(String text) {
            try {
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(hash, 0, 12);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is part of every Java", e);
            }
        }
    }

    private static String baseName(Path videoFile) {
        return VideoFiles.withoutExtension(videoFile.getFileName().toString());
    }

    private static List<String> fileNames(Path directory) {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) {
                Path name = entry.getFileName();
                if (name != null) {
                    names.add(name.toString());
                }
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        return names;
    }
}

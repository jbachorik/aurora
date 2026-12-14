package mediacenter.ingest;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.media.VideoFiles;
import mediacenter.scrape.MovieEvidenceCollector;

/**
 * Finds the video files in a folder that are worth looking at.
 *
 * <p>Only finished videos count. A download in progress is recognised by the
 * extension its client gives it and passed over; so are a ripper's sample
 * clips, disc images — a video extension, but not something that is converted
 * as one file — and everything that is not video at all.
 */
final class DownloadScanner {

    private static final Logger LOG = Logger.getLogger(DownloadScanner.class.getName());

    /** What download clients call a file they have not finished. */
    private static final Set<String> PARTIAL_EXTENSIONS = Set.of("part", "!qb", "crdownload");

    /** Video extensions that are not one film in one file. */
    private static final Set<String> NOT_CONVERTIBLE = Set.of("iso", "vob");

    /**
     * @param file   the video
     * @param base   the folder it was found under — the watched folder, which
     *               is what its original is later moved within
     * @param folder the name of the folder the file sits in, when that is not
     *               the base itself: a download's own folder, usually named
     *               better than the file
     */
    record Candidate(Path file, Path base, long size, long lastModified, Optional<String> folder) {

        String fileName() {
            return file.getFileName().toString();
        }
    }

    private final Predicate<String> hiddenFolder;

    DownloadScanner(Predicate<String> hiddenFolder) {
        this.hiddenFolder = hiddenFolder;
    }

    static boolean isPartialDownload(String fileName) {
        return PARTIAL_EXTENSIONS.contains(VideoFiles.extensionOf(fileName).toLowerCase(Locale.ROOT));
    }

    static boolean isIngestable(String fileName) {
        return VideoFiles.isVideoFileName(fileName)
                && !VideoFiles.isJunk(fileName)
                && !NOT_CONVERTIBLE.contains(VideoFiles.extensionOf(fileName))
                && !MovieEvidenceCollector.isSample(fileName);
    }

    /** Every ingestable video under a folder, in a stable order. A single file is itself. */
    List<Candidate> scan(Path base) {
        List<Candidate> found = new ArrayList<>();
        if (Files.isRegularFile(base)) {
            Path parent = base.toAbsolutePath().getParent();
            if (isIngestable(base.getFileName().toString())) {
                candidate(base, parent).ifPresent(found::add);
            }
            return found;
        }
        try {
            Files.walkFileTree(base, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    if (directory.equals(base)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = directory.getFileName().toString();
                    return hiddenFolder.test(name) || VideoFiles.isJunk(name)
                            ? FileVisitResult.SKIP_SUBTREE
                            : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    String name = file.getFileName().toString();
                    if (attributes.isRegularFile() && isIngestable(name)) {
                        Path parent = file.getParent();
                        found.add(new Candidate(file, base, attributes.size(),
                                attributes.lastModifiedTime().toMillis(),
                                parent.equals(base)
                                        ? Optional.empty()
                                        : Optional.of(parent.getFileName().toString())));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException failure) {
                    LOG.log(Level.INFO, () -> "Could not look at " + file + ": " + failure);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Could not read " + base);
        }
        found.sort(Comparator.comparing(candidate -> candidate.file().toString()));
        return found;
    }

    /**
     * The folders directly inside a watched folder that hold no ingestable
     * video anywhere below them — games, archives, music.
     */
    List<Path> foldersWithoutVideo(Path base, List<Candidate> candidates) {
        List<Path> empty = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(base, Files::isDirectory)) {
            for (Path folder : stream) {
                String name = folder.getFileName().toString();
                if (hiddenFolder.test(name) || VideoFiles.isJunk(name)) {
                    continue;
                }
                if (candidates.stream().noneMatch(candidate -> candidate.file().startsWith(folder))) {
                    empty.add(folder);
                }
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        empty.sort(Comparator.comparing(Path::toString));
        return empty;
    }

    private static Optional<Candidate> candidate(Path file, Path base) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return Optional.of(new Candidate(file, base, attributes.size(),
                    attributes.lastModifiedTime().toMillis(), Optional.empty()));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }
}

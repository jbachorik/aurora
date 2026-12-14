package mediacenter.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Small copies of photographs, kept on the server's own disk within a room of
 * a set size: past it, the copies looked at longest ago go first.
 *
 * <p>A copy's file time is when it was last looked at, so the order outlives
 * the server. A copy is named after the photograph's path, size and time and
 * the size it was made for: a changed photograph makes a new copy, and the
 * stale one ages out.
 */
final class PhotoCache {

    private static final Logger LOG = Logger.getLogger(PhotoCache.class.getName());

    /** Clearing stops this far below the limit, so a full room is not swept for every copy. */
    static final double SWEEP_TO = 0.9;

    private static final String SUFFIX = ".jpg";

    private final Path folder;
    private final long limitBytes;
    private final Clock clock;
    private final Map<String, Long> sizes = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Optional<Path>>> making = new ConcurrentHashMap<>();
    private long total;

    PhotoCache(Path folder, long limitBytes, Clock clock) {
        this.folder = folder;
        this.limitBytes = limitBytes;
        this.clock = clock;
        load();
    }

    /** Takes stock of the copies kept before. */
    private void load() {
        if (!Files.isDirectory(folder)) {
            return;
        }
        try (DirectoryStream<Path> copies = Files.newDirectoryStream(folder, "*" + SUFFIX)) {
            for (Path copy : copies) {
                long size = Files.size(copy);
                sizes.put(copy.getFileName().toString(), size);
                synchronized (this) {
                    total += size;
                }
            }
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not read the photo cache at " + folder + ": " + e.getMessage());
        }
        sweep();
    }

    /**
     * The copy of a photograph at a size: the one kept, or one made now. A
     * copy asked for twice at once is made once.
     *
     * @param key  what tells this photograph at this size from any other
     * @param make makes the copy; empty when it cannot
     */
    Optional<Path> copy(String key, Supplier<Optional<byte[]>> make) {
        String name = digest(key) + SUFFIX;
        Path copy = folder.resolve(name);
        if (sizes.containsKey(name) && Files.isRegularFile(copy)) {
            touch(copy);
            return Optional.of(copy);
        }
        CompletableFuture<Optional<Path>> mine = new CompletableFuture<>();
        CompletableFuture<Optional<Path>> theirs = making.putIfAbsent(name, mine);
        if (theirs != null) {
            return theirs.join();
        }
        try {
            Optional<Path> made = make.get().flatMap(bytes -> keep(name, copy, bytes));
            mine.complete(made);
            return made;
        } catch (RuntimeException e) {
            mine.complete(Optional.empty());
            throw e;
        } finally {
            making.remove(name);
        }
    }

    private Optional<Path> keep(String name, Path copy, byte[] bytes) {
        try {
            Files.createDirectories(folder);
            Path partial = folder.resolve(name + ".partial");
            Files.write(partial, bytes);
            Files.move(partial, copy, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            touch(copy);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep a photo copy in " + folder + ": " + e.getMessage());
            return Optional.empty();
        }
        Long before = sizes.put(name, (long) bytes.length);
        synchronized (this) {
            total += bytes.length - (before == null ? 0 : before);
        }
        sweep();
        return Optional.of(copy);
    }

    private void touch(Path copy) {
        try {
            Files.setLastModifiedTime(copy, FileTime.from(clock.instant()));
        } catch (IOException ignored) {
            // The order is a little off; nothing worse.
        }
    }

    /** Takes away the copies looked at longest ago while the room is over its limit. */
    synchronized void sweep() {
        if (total <= limitBytes) {
            return;
        }
        record Kept(Path path, String name, long size, FileTime lastLooked) {
        }
        List<Kept> kept = new ArrayList<>();
        for (String name : sizes.keySet()) {
            Path path = folder.resolve(name);
            try {
                BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
                kept.add(new Kept(path, name, attributes.size(), attributes.lastModifiedTime()));
            } catch (IOException e) {
                Long size = sizes.remove(name);
                total -= size == null ? 0 : size;
            }
        }
        kept.sort(Comparator.comparing(Kept::lastLooked));
        long goal = (long) (limitBytes * SWEEP_TO);
        for (Kept oldest : kept) {
            if (total <= goal) {
                break;
            }
            try {
                Files.deleteIfExists(oldest.path());
                sizes.remove(oldest.name());
                total -= oldest.size();
            } catch (IOException e) {
                LOG.log(Level.FINE, () -> "Could not take away " + oldest.path());
            }
        }
    }

    /** How much room the copies take. */
    synchronized long bytes() {
        return total;
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8))).substring(0, 32);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

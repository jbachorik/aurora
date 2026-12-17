package mediacenter.server;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.media.EpisodeOrder;
import mediacenter.media.VideoFiles;

/**
 * Folder listings that never make a request wait on the share.
 *
 * <p>The library lives on a network share that answers in milliseconds on a
 * good day and stalls for minutes on a bad one. So a folder is read on a thread
 * of its own, and a request waits for it only so long:
 *
 * <ul>
 *   <li>a folder read recently is answered from memory;</li>
 *   <li>one read a while ago is answered from memory too, and read again
 *       behind the answer — a stale listing beats a spinner;</li>
 *   <li>one never read is waited for up to the timeout, and after that the
 *       answer is "still loading" while the read carries on, to be there for
 *       the next request.</li>
 * </ul>
 *
 * <p>A read that fails leaves an earlier good listing in place.
 */
final class Listings implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(Listings.class.getName());

    /** Reads in flight at once: enough to feel instant, too few to flood a NAS. */
    private static final int PARALLEL_READS = 8;

    /** How long a failed read is remembered before the folder is tried again. */
    private static final long ERROR_MAX_AGE_MILLIS = 5_000;

    /** One line of a folder. Only folders and videos are lines; the rest are just names. */
    record Entry(String name, boolean directory, long size, long lastModified) {
    }

    /**
     * @param entries   sub-folders first, sorted by name with numbers read as
     *                  numbers, then videos in the order they are watched
     *                  (see {@link EpisodeOrder})
     * @param fileNames every file in the folder — what artwork and subtitle
     *                  sidecars are picked from
     * @param error     why the folder could not be read; then there are no entries
     * @param photos    the photographs in the folder, sorted by name with
     *                  numbers read as numbers: lines only in a photo root,
     *                  where a folder's pictures are its content, not its art
     * @param tracks    the music in the folder, sorted the same way: lines
     *                  only in a music root
     */
    record Listing(List<Entry> entries, Set<String> fileNames, Optional<String> error, List<Entry> photos,
            List<Entry> tracks) {

        Listing(List<Entry> entries, Set<String> fileNames, Optional<String> error) {
            this(entries, fileNames, error, List.of(), List.of());
        }

        Listing(List<Entry> entries, Set<String> fileNames, Optional<String> error, List<Entry> photos) {
            this(entries, fileNames, error, photos, List.of());
        }

        static Listing failed(String message) {
            return new Listing(List.of(), Set.of(), Optional.of(message));
        }

        Optional<Entry> entry(String name) {
            return entries.stream().filter(entry -> entry.name().equals(name)).findFirst();
        }
    }

    private static final class Slot {
        private Listing value;
        private long loadedAt;
        private CompletableFuture<Listing> inFlight;
    }

    private final Function<Path, Listing> reader;
    private final long timeoutMillis;
    private final long maxAgeMillis;
    private final LongSupplier clock;
    private final Map<Path, Slot> slots = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore permits = new Semaphore(PARALLEL_READS);

    Listings(Predicate<String> hiddenFolder, Duration timeout, Duration maxAge) {
        this(directory -> read(directory, hiddenFolder), timeout, maxAge, System::currentTimeMillis);
    }

    Listings(Function<Path, Listing> reader, Duration timeout, Duration maxAge, LongSupplier clock) {
        this.reader = reader;
        this.timeoutMillis = timeout.toMillis();
        this.maxAgeMillis = maxAge.toMillis();
        this.clock = clock;
    }

    /**
     * The folder's listing.
     *
     * @return empty while the folder is still being read for the first time
     */
    Optional<Listing> list(Path directory) {
        Slot slot = slots.computeIfAbsent(directory, key -> new Slot());
        CompletableFuture<Listing> pending;
        synchronized (slot) {
            if (slot.value != null) {
                long age = clock.getAsLong() - slot.loadedAt;
                long allowed = slot.value.error().isPresent() ? ERROR_MAX_AGE_MILLIS : maxAgeMillis;
                if (age <= allowed) {
                    return Optional.of(slot.value);
                }
                if (slot.value.error().isEmpty()) {
                    load(directory, slot);
                    return Optional.of(slot.value);
                }
            }
            pending = load(directory, slot);
        }
        try {
            return Optional.of(pending.get(timeoutMillis, TimeUnit.MILLISECONDS));
        } catch (TimeoutException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException e) {
            return Optional.of(Listing.failed("This folder could not be read."));
        }
    }

    /**
     * The folder's listing if it has been read, without waiting for it: a
     * folder not read yet starts being read and is empty for now. An old
     * listing is refreshed behind the answer, as {@link #list} does.
     */
    Optional<Listing> known(Path directory) {
        Slot slot = slots.computeIfAbsent(directory, key -> new Slot());
        synchronized (slot) {
            if (slot.value == null) {
                load(directory, slot);
                return Optional.empty();
            }
            long allowed = slot.value.error().isPresent() ? ERROR_MAX_AGE_MILLIS : maxAgeMillis;
            if (clock.getAsLong() - slot.loadedAt > allowed) {
                load(directory, slot);
            }
            return Optional.of(slot.value);
        }
    }

    /** Drops what is known about a folder, so the next request reads it afresh. */
    void forget(Path directory) {
        slots.remove(directory);
    }

    /** Starts a read unless one is already under way; the caller holds the slot. */
    private CompletableFuture<Listing> load(Path directory, Slot slot) {
        if (slot.inFlight != null) {
            return slot.inFlight;
        }
        CompletableFuture<Listing> future = new CompletableFuture<>();
        slot.inFlight = future;
        executor.execute(() -> {
            Listing result;
            try {
                permits.acquire();
                try {
                    result = reader.apply(directory);
                } finally {
                    permits.release();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                result = Listing.failed("Interrupted");
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, e, () -> "Could not list " + directory);
                result = Listing.failed("This folder could not be read.");
            }
            Listing answer;
            synchronized (slot) {
                // A failure never replaces a listing that worked: the folder
                // is most likely still what it was, and the share is not.
                if (result.error().isEmpty() || slot.value == null || slot.value.error().isPresent()) {
                    slot.value = result;
                }
                slot.loadedAt = clock.getAsLong();
                slot.inFlight = null;
                answer = slot.value;
            }
            future.complete(answer);
        });
        return future;
    }

    @Override
    public void close() {
        Shutdown.now(executor);
    }

    // -- reading a folder --------------------------------------------------------

    /**
     * Reads one folder: one pass, one attribute read per entry.
     *
     * <p>The same rules as the media center's own scanner — junk, hidden and
     * system entries are skipped, folders come first — plus the sizes a client
     * needs, which is why this is a pass of its own rather than a second round
     * of trips to the share on top of the scanner's.
     */
    static Listing read(Path directory, Predicate<String> hiddenFolder) {
        List<Entry> folders = new ArrayList<>();
        List<Entry> videos = new ArrayList<>();
        List<Entry> photos = new ArrayList<>();
        List<Entry> tracks = new ArrayList<>();
        Set<String> fileNames = new LinkedHashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) {
                Path fileNamePath = entry.getFileName();
                if (fileNamePath == null) {
                    continue;
                }
                String name = fileNamePath.toString();
                if (VideoFiles.isJunk(name)) {
                    continue;
                }
                Optional<BasicFileAttributes> attributes = attributes(entry);
                if (attributes.isEmpty() || isHiddenOrSystem(attributes.get())) {
                    continue;
                }
                BasicFileAttributes basic = attributes.get();
                long modified = basic.lastModifiedTime().toMillis();
                if (basic.isDirectory()) {
                    if (!hiddenFolder.test(name)) {
                        folders.add(new Entry(name, true, 0, modified));
                    }
                } else if (basic.isRegularFile()) {
                    fileNames.add(name);
                    if (VideoFiles.isVideoFileName(name)) {
                        videos.add(new Entry(name, false, basic.size(), modified));
                    } else if (PhotoFormats.isPhotoFileName(name)) {
                        photos.add(new Entry(name, false, basic.size(), modified));
                    } else if (MusicFiles.isAudioFileName(name)) {
                        tracks.add(new Entry(name, false, basic.size(), modified));
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not list " + directory + ": " + e);
            return Listing.failed("This folder cannot be reached right now.");
        }
        // "Season 2" before "Season 10"; episodes in the order they are watched.
        folders.sort(Comparator.comparing(Entry::name, EpisodeOrder.NATURAL));
        EpisodeOrder.sort(videos, Entry::name);
        photos.sort(Comparator.comparing(Entry::name, EpisodeOrder.NATURAL));
        tracks.sort(Comparator.comparing(Entry::name, EpisodeOrder.NATURAL));
        List<Entry> entries = new ArrayList<>(folders);
        entries.addAll(videos);
        return new Listing(List.copyOf(entries), Set.copyOf(fileNames), Optional.empty(), List.copyOf(photos),
                List.copyOf(tracks));
    }

    private static Optional<BasicFileAttributes> attributes(Path entry) {
        try {
            // On Windows this one call also yields the hidden and system flags.
            return Optional.of(Files.readAttributes(entry, DosFileAttributes.class));
        } catch (UnsupportedOperationException e) {
            try {
                return Optional.of(Files.readAttributes(entry, BasicFileAttributes.class));
            } catch (IOException | RuntimeException inner) {
                return Optional.empty();
            }
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static boolean isHiddenOrSystem(BasicFileAttributes attributes) {
        return attributes instanceof DosFileAttributes dos && (dos.isHidden() || dos.isSystem());
    }
}

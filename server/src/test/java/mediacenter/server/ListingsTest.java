package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.server.Listings.Entry;
import mediacenter.server.Listings.Listing;

class ListingsTest {

    private static final Path FOLDER = Path.of("library", "Series");

    private static Listing listingOf(String... names) {
        List<Entry> entries = List.of(names).stream().map(name -> new Entry(name, true, 0, 0)).toList();
        return new Listing(entries, Set.of(), Optional.empty());
    }

    @Test
    @DisplayName("a folder that stalls is answered 'still loading', and is there once the read finishes")
    void aStalledReadDoesNotHoldTheRequest() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        try (Listings listings = new Listings(directory -> {
            reads.incrementAndGet();
            await(release);
            return listingOf("The Lamplighters");
        }, Duration.ofMillis(50), Duration.ofMinutes(1), System::currentTimeMillis)) {

            assertTrue(listings.list(FOLDER).isEmpty());
            // Asking again joins the read already under way instead of starting another.
            assertTrue(listings.list(FOLDER).isEmpty());
            assertEquals(1, reads.get());

            release.countDown();
            Optional<Listing> listing = waitFor(listings);
            assertEquals("The Lamplighters", listing.orElseThrow().entries().getFirst().name());
            assertEquals(1, reads.get());
        }
    }

    @Test
    @DisplayName("asked for without waiting, a folder not read yet starts being read and is there once it is")
    void knownStartsTheReadWithoutWaiting() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        try (Listings listings = new Listings(directory -> {
            reads.incrementAndGet();
            started.countDown();
            await(release);
            return listingOf("The Lamplighters");
        }, Duration.ofSeconds(5), Duration.ofMinutes(1), System::currentTimeMillis)) {

            long before = System.nanoTime();
            assertTrue(listings.known(FOLDER).isEmpty());
            assertTrue(listings.known(FOLDER).isEmpty());
            assertTrue(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(4));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertEquals(1, reads.get());

            release.countDown();
            Optional<Listing> listing = Optional.empty();
            for (int i = 0; i < 250 && listing.isEmpty(); i++) {
                Thread.sleep(20);
                listing = listings.known(FOLDER);
            }
            assertEquals("The Lamplighters", listing.orElseThrow().entries().getFirst().name());
            assertEquals(1, reads.get());
        }
    }

    @Test
    @DisplayName("an old listing is served at once and refreshed behind the answer")
    void aStaleListingIsServedWhileItRefreshes() throws InterruptedException {
        AtomicLong now = new AtomicLong(0);
        AtomicInteger reads = new AtomicInteger();
        CountDownLatch secondRead = new CountDownLatch(1);
        try (Listings listings = new Listings(directory -> {
            if (reads.incrementAndGet() == 1) {
                return listingOf("old");
            }
            secondRead.countDown();
            return listingOf("new");
        }, Duration.ofSeconds(5), Duration.ofSeconds(60), now::get)) {

            assertEquals("old", listings.list(FOLDER).orElseThrow().entries().getFirst().name());
            now.set(30_000);
            assertEquals("old", listings.list(FOLDER).orElseThrow().entries().getFirst().name());
            assertEquals(1, reads.get());

            now.set(61_000);
            assertEquals("old", listings.list(FOLDER).orElseThrow().entries().getFirst().name());
            assertTrue(secondRead.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 100 && !listings.list(FOLDER).orElseThrow().entries().getFirst().name().equals("new"); i++) {
                Thread.sleep(20);
            }
            assertEquals("new", listings.list(FOLDER).orElseThrow().entries().getFirst().name());
        }
    }

    @Test
    @DisplayName("a failed refresh keeps the listing that worked")
    void aFailureDoesNotReplaceAGoodListing() throws InterruptedException {
        AtomicLong now = new AtomicLong(0);
        AtomicInteger reads = new AtomicInteger();
        try (Listings listings = new Listings(directory -> reads.incrementAndGet() == 1
                ? listingOf("good")
                : Listing.failed("unreachable"), Duration.ofSeconds(5), Duration.ofSeconds(60), now::get)) {

            assertEquals("good", listings.list(FOLDER).orElseThrow().entries().getFirst().name());
            now.set(61_000);
            listings.list(FOLDER);
            for (int i = 0; i < 100 && reads.get() < 2; i++) {
                Thread.sleep(20);
            }
            Thread.sleep(50);
            Listing after = listings.list(FOLDER).orElseThrow();
            assertTrue(after.error().isEmpty());
            assertEquals("good", after.entries().getFirst().name());
        }
    }

    @Test
    @DisplayName("a real folder: folders first, videos with sizes, hidden and junk left out")
    void readsAFolder(@TempDir Path temp) throws IOException {
        Files.createDirectories(temp.resolve("Season 02"));
        Files.createDirectories(temp.resolve("Season 01"));
        Files.createDirectories(temp.resolve("_originals"));
        Files.createDirectories(temp.resolve("@eaDir"));
        Files.write(temp.resolve("b.mp4"), new byte[10]);
        Files.write(temp.resolve("A.mkv"), new byte[20]);
        Files.write(temp.resolve("poster.jpg"), new byte[5]);
        Files.write(temp.resolve("b.vtt"), new byte[5]);
        Files.write(temp.resolve(".hidden.mp4"), new byte[5]);
        Files.write(temp.resolve("Thumbs.db"), new byte[5]);

        Listing listing = Listings.read(temp, name -> name.startsWith("_") || name.equalsIgnoreCase("@eaDir"));

        assertTrue(listing.error().isEmpty());
        assertEquals(List.of("Season 01", "Season 02", "A.mkv", "b.mp4"),
                listing.entries().stream().map(Entry::name).toList());
        assertEquals(20, listing.entry("A.mkv").orElseThrow().size());
        assertFalse(listing.entry("A.mkv").orElseThrow().directory());
        assertEquals(Set.of("b.mp4", "A.mkv", "poster.jpg", "b.vtt"), listing.fileNames());
    }

    @Test
    void aFolderThatIsNotThereIsAnErrorNotAnException(@TempDir Path temp) {
        Listing listing = Listings.read(temp.resolve("missing"), name -> false);

        assertTrue(listing.error().isPresent());
        assertTrue(listing.entries().isEmpty());
    }

    private static Optional<Listing> waitFor(Listings listings) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Optional<Listing> listing = listings.list(FOLDER);
            if (listing.isPresent()) {
                return listing;
            }
            Thread.sleep(10);
        }
        return Optional.empty();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

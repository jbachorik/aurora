package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PhotoCacheTest {

    @TempDir
    Path folder;

    /** A clock moved on by hand. */
    private static final class Ticking extends Clock {
        private Instant now = Instant.parse("2026-12-13T10:00:00Z");

        void tick() {
            now = now.plusSeconds(60);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private static Optional<byte[]> bytes(int size) {
        return Optional.of(new byte[size]);
    }

    @Test
    @DisplayName("a copy is made once and then served from the room")
    void madeOnce() {
        PhotoCache cache = new PhotoCache(folder, 10_000, new Ticking());
        AtomicInteger made = new AtomicInteger();
        Path first = cache.copy("a", () -> { made.incrementAndGet(); return bytes(100); }).orElseThrow();
        Path again = cache.copy("a", () -> { made.incrementAndGet(); return bytes(100); }).orElseThrow();
        assertEquals(first, again);
        assertEquals(1, made.get());
        assertEquals(100, cache.bytes());
    }

    @Test
    @DisplayName("past its room, the copies looked at longest ago go first")
    void leastRecentlyLookedAtGoes() {
        Ticking clock = new Ticking();
        PhotoCache cache = new PhotoCache(folder, 1_000, clock);
        Path a = cache.copy("a", () -> bytes(400)).orElseThrow();
        clock.tick();
        Path b = cache.copy("b", () -> bytes(400)).orElseThrow();
        clock.tick();
        cache.copy("a", () -> bytes(400));          // a looked at again: b is now the oldest
        clock.tick();
        Path c = cache.copy("c", () -> bytes(400)).orElseThrow();
        assertTrue(Files.exists(a));
        assertFalse(Files.exists(b));
        assertTrue(Files.exists(c));
        assertEquals(800, cache.bytes());
    }

    @Test
    @DisplayName("the room is taken stock of again when the server starts, and kept within its limit")
    void stockOutlivesTheServer() {
        Ticking clock = new Ticking();
        PhotoCache before = new PhotoCache(folder, 10_000, clock);
        before.copy("a", () -> bytes(600));
        clock.tick();
        before.copy("b", () -> bytes(600));
        PhotoCache after = new PhotoCache(folder, 1_000, clock);
        assertEquals(600, after.bytes());
        AtomicInteger made = new AtomicInteger();
        after.copy("b", () -> { made.incrementAndGet(); return bytes(600); });
        assertEquals(0, made.get(), "the newer copy was kept");
    }

    @Test
    @DisplayName("a photograph that cannot be read leaves nothing behind")
    void nothingMade() {
        PhotoCache cache = new PhotoCache(folder, 1_000, new Ticking());
        assertTrue(cache.copy("a", Optional::empty).isEmpty());
        assertEquals(0, cache.bytes());
    }
}

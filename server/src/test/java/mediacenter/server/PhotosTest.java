package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import mediacenter.config.TvSettings;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PhotosTest {

    @TempDir
    Path library;

    @TempDir
    Path cache;

    private Photos photos() {
        return new Photos(new TvSettings.Photos(cache, 64, 8), Optional::empty, name -> name.equals("hidden"),
                Runnable::run, Clock.systemUTC());
    }

    private void picture(String path, int width, int height) throws IOException {
        Path file = library.resolve(path);
        Files.createDirectories(file.getParent());
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, Color.RED.getRGB());
        String format = path.endsWith(".png") ? "png" : "jpeg";
        ImageIO.write(image, format, file.toFile());
    }

    @Test
    @DisplayName("sizes are rounded up to steps, no larger than a 4K screen")
    void sizeSteps() {
        assertArrayEquals(new int[] {1920, 1280}, Photos.fitted(1920, 1080));
        assertArrayEquals(new int[] {3840, 2160}, Photos.fitted(7680, 4320));
        assertArrayEquals(new int[] {320, 320}, Photos.fitted(0, -5));
    }

    @Test
    @DisplayName("a photograph is made no larger than asked, keeping its shape, and never larger than it was")
    void copiesFit() throws IOException {
        picture("big.jpg", 4000, 3000);
        picture("small.png", 200, 100);
        Photos photos = photos();
        BufferedImage big = ImageIO.read(Files.newInputStream(photos.copy(library.resolve("big.jpg"), 1920, 1080)
                .orElseThrow()));
        assertEquals(1707, big.getWidth());
        assertEquals(1280, big.getHeight());
        BufferedImage small = ImageIO.read(Files.newInputStream(photos.copy(library.resolve("small.png"), 1920, 1080)
                .orElseThrow()));
        assertEquals(200, small.getWidth());
        assertTrue(photos.copy(library.resolve("missing.jpg"), 1920, 1080).isEmpty());
    }

    @Test
    @DisplayName("a photograph standing on its side is turned upright and fitted as it stands")
    void turnedUpright() throws IOException {
        BufferedImage source = new BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB);
        BufferedImage turned = PhotoResizer.fitted(source, 90, 1000, 100);
        assertEquals(50, turned.getWidth());
        assertEquals(100, turned.getHeight());
        BufferedImage back = ImageIO.read(new ByteArrayInputStream(PhotoResizer.jpeg(turned)));
        assertEquals(50, back.getWidth());
    }

    @Test
    @DisplayName("a photograph that cannot be read is not the model's failure; one the model does not answer for is")
    void unreadableIsNotAFailure() throws IOException {
        Path broken = library.resolve("IMG_0001.jpg");
        Files.write(broken, new byte[] {1, 2, 3, 4});
        picture("fine.jpg", 40, 30);
        AtomicInteger asked = new AtomicInteger();
        PhotoLabeller.Labeller silent = (jpeg, known) -> {
            asked.incrementAndGet();
            return Optional.empty();
        };
        Photos photos = photos();
        assertTrue(photos.label(broken, silent));
        assertEquals(0, asked.get());
        assertFalse(photos.label(library.resolve("fine.jpg"), silent));
        assertEquals(1, asked.get());
    }

    @Test
    @DisplayName("a slideshow holds every photograph below in the order taken, whatever their folders, hidden folders left out")
    void slideshowOrder() throws IOException {
        picture("b.jpg", 10, 10);
        picture("a 2.jpg", 10, 10);
        picture("Day 2/x.jpg", 10, 10);
        picture("Day 10/y.png", 10, 10);
        picture("hidden/z.jpg", 10, 10);
        Files.writeString(library.resolve("notes.txt"), "");
        // No camera dates in these: their files' times order them.
        time("Day 10/y.png", 1);
        time("b.jpg", 2);
        time("Day 2/x.jpg", 3);
        time("a 2.jpg", 3);
        Photos.Page page = photos().page(library, 0, 100);
        assertTrue(page.complete());
        assertEquals(List.of("Day 10/y.png", "b.jpg", "a 2.jpg", "Day 2/x.jpg"), page.photos(),
                "all in the order taken; those of the same moment, the folder's own first, then its folders as listed");
        assertEquals(4, page.found());
        assertEquals(List.of("a 2.jpg", "Day 2/x.jpg"), photos().page(library, 2, 100).photos());
    }

    private void time(String path, int hour) throws IOException {
        Files.setLastModifiedTime(library.resolve(path),
                FileTime.from(Instant.parse("2024-06-01T00:00:00Z").plusSeconds(3600L * hour)));
    }
}

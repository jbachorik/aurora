package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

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
    @DisplayName("a slideshow holds a folder's photographs, then its folders', in order, hidden folders left out")
    void slideshowOrder() throws IOException {
        picture("b.jpg", 10, 10);
        picture("a 10.jpg", 10, 10);
        picture("a 2.jpg", 10, 10);
        picture("Day 2/x.jpg", 10, 10);
        picture("Day 10/y.png", 10, 10);
        picture("hidden/z.jpg", 10, 10);
        Files.writeString(library.resolve("notes.txt"), "");
        Photos.Page page = photos().page(library, 0, 100);
        assertTrue(page.complete());
        assertEquals(List.of("a 2.jpg", "a 10.jpg", "b.jpg", "Day 2/x.jpg", "Day 10/y.png"), page.photos());
        Photos.Page rest = photos().page(library, 3, 100);
        assertEquals(List.of("Day 2/x.jpg", "Day 10/y.png"), rest.photos());
    }
}

package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScrapeLocationsTest {

    @TempDir
    Path temp;

    private static ScrapedMetadata metadata() {
        return new ScrapedMetadata("TMDB", 1396, "Breaking Bad", Optional.of(2008), Optional.of("A teacher."),
                Optional.empty(), "breaking.bad", Instant.parse("2026-12-13T10:00:00Z"), Optional.of(62));
    }

    @Test
    @DisplayName("kept in a folder of their own, metadata leaves the media folder as it was")
    void keepsMetadataAwayFromTheMedia() throws IOException {
        Path media = Files.createDirectories(temp.resolve("media").resolve("breaking.bad"));
        Path base = temp.resolve("state").resolve("scraped");
        ScrapedMetadataStore store = ScrapedMetadataStore.series(ScrapeLocations.inFolder(base));

        assertFalse(store.exists(media));
        assertFalse(Files.exists(base), "asking must not make folders");

        assertTrue(store.save(media, metadata()));

        assertTrue(store.exists(media));
        assertEquals(Optional.of(metadata()), store.load(media));
        assertEquals(List.of(), list(media));
        try (Stream<Path> titles = Files.list(base)) {
            Path folder = titles.findFirst().orElseThrow();
            assertTrue(Files.readString(folder.resolve("subject.txt")).contains("breaking.bad"));
        }
    }

    @Test
    @DisplayName("a poster goes to the title's own folder, unless the media shows a cover already")
    void placesPosters() throws IOException {
        Path withCover = Files.createDirectories(temp.resolve("media").resolve("Covered"));
        Files.write(withCover.resolve("folder.jpg"), new byte[] {1});
        Path bare = Files.createDirectories(temp.resolve("media").resolve("Bare"));
        ScrapeLocations.InFolder locations = ScrapeLocations.inFolder(temp.resolve("scraped"));

        assertEquals(Optional.empty(), locations.posterTarget(withCover, "jpg"));
        Path target = locations.posterTarget(bare, "jpg").orElseThrow();
        assertTrue(target.startsWith(temp.resolve("scraped")));
        assertEquals(Optional.empty(), locations.poster(bare));

        Files.write(target, new byte[] {1, 2});
        assertEquals(Optional.of(target), locations.poster(bare));
        assertEquals(Optional.empty(), locations.posterTarget(bare, "jpg"), "one poster is enough");
    }

    @Test
    @DisplayName("films sharing a folder each keep their own")
    void keepsEachFilmApart() throws IOException {
        Path folder = Files.createDirectories(temp.resolve("media").resolve("Trilogy"));
        Path first = Files.write(folder.resolve("One.mkv"), new byte[1]);
        Path second = Files.write(folder.resolve("Two.mkv"), new byte[1]);
        ScrapedMetadataStore store = ScrapedMetadataStore.movies(ScrapeLocations.inFolder(temp.resolve("scraped")));

        store.saveForVideo(first, metadata());

        assertTrue(store.existsForVideo(first));
        assertFalse(store.existsForVideo(second));
        assertFalse(store.exists(folder));
        assertEquals(List.of("One.mkv", "Two.mkv"), list(folder));
    }

    private static List<String> list(Path folder) throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }
}

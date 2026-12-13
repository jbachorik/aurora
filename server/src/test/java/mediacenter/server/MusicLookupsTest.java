package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.server.MusicIdentity.Album;
import mediacenter.server.MusicIdentity.Track;

class MusicLookupsTest {

    @TempDir
    Path folder;

    @Test
    @DisplayName("an album is told from its folders: year and edition left out, or 'Artist - Album'")
    void albumFromFolders() {
        assertEquals("Blackbird", MusicIdentity.cleanAlbum("2007 - Blackbird [US Edition]"));
        assertEquals("Worlds Collide", MusicIdentity.cleanAlbum("Worlds Collide (Special Edition)"));
        assertEquals(Optional.of(new Album("Alter Bridge", "Blackbird")),
                MusicIdentity.fromFolders(List.of("Alter Bridge", "2007 - Blackbird")));
        assertEquals(Optional.of(new Album("Rafael Kubelik", "Gustav Mahler - Symphonies Nos. 1-10")),
                MusicIdentity.fromFolders(List.of("Rafael Kubelik - Gustav Mahler - Symphonies Nos. 1-10 [10CD]")));
        assertEquals(Optional.empty(), MusicIdentity.fromFolders(List.of("Apocalyptica")));
        assertEquals(Optional.of("Apocalyptica"), MusicIdentity.artist(List.of("Apocalyptica")));
        assertEquals(Optional.empty(), MusicIdentity.artist(List.of("Alter Bridge", "2007 - Blackbird")));
    }

    @Test
    @DisplayName("names are the same give or take punctuation, case, 'The' and '&'")
    void sameNames() {
        assertTrue(MusicIdentity.same("AC/DC", "AcDc"));
        assertTrue(MusicIdentity.same("The Beatles", "Beatles"));
        assertTrue(MusicIdentity.same("Simon & Garfunkel", "Simon and Garfunkel"));
        assertTrue(MusicIdentity.same("Blackbird (Deluxe)", "Blackbird"));
        assertFalse(MusicIdentity.same("Blur", "Blue"));
        assertFalse(MusicIdentity.same("AC", "ACDC"), "too short a part to count");
    }

    @Test
    @DisplayName("a track without tags is told from its name and folders")
    void trackFromFolders() throws IOException {
        Path file = folder.resolve("08 - Blackbird.mp3");
        Files.writeString(file, "not really music");
        assertEquals(Optional.of(new Track("Alter Bridge", "Blackbird", Optional.of("Blackbird"), Optional.empty())),
                MusicIdentity.track(file, List.of("Alter Bridge", "2007 - Blackbird")));
    }

    @Test
    @DisplayName("only a catalogue result by the artist asked for, of the album asked for, is taken")
    void catalogueResults() {
        String albums = """
                {"data": [
                  {"title": "Blackbird", "cover_xl": "https://img/wrong.jpg", "artist": {"name": "The Beatles"}},
                  {"title": "Blackbird (Deluxe Edition)", "cover_xl": "https://img/right.jpg", "artist": {"name": "Alter Bridge"}}
                ]}""";
        assertEquals(Optional.of(URI.create("https://img/right.jpg")),
                MusicCovers.chosen(new MusicCovers.AlbumQuery("Alter Bridge", "Blackbird"), albums));
        assertEquals(Optional.empty(), MusicCovers.chosen(new MusicCovers.AlbumQuery("Alter Bridge", "Fortress"), albums));
        String artists = """
                {"data": [
                  {"name": "AC/DC", "picture_xl": "https://img/artist//1000x1000.jpg"},
                  {"name": "AC/DC", "picture_xl": "https://img/artist/abc/1000x1000.jpg"}
                ]}""";
        assertEquals(Optional.of(URI.create("https://img/artist/abc/1000x1000.jpg")),
                MusicCovers.chosen(new MusicCovers.ArtistQuery("AcDc"), artists), "Deezer's stand-in passed over");
        assertEquals(Optional.empty(), MusicCovers.chosen(new MusicCovers.ArtistQuery("x"), "not json"));
    }

    @Test
    @DisplayName("a cover is looked up once, kept, and a folder nothing was found for is not asked about again soon")
    void coversKept() throws IOException {
        AtomicInteger asked = new AtomicInteger();
        MusicCovers covers = new MusicCovers(folder.resolve("covers"), query -> {
            asked.incrementAndGet();
            return query instanceof MusicCovers.ArtistQuery artist && artist.artist().equals("Found")
                    ? Optional.of(URI.create("https://img/x.jpg")) : Optional.empty();
        }, picture -> Optional.of(new byte[] {1, 2, 3}), Clock.systemUTC());
        assertEquals(Optional.empty(), covers.cover("Music/Found", () -> Optional.of(new MusicCovers.ArtistQuery("Found"))));
        Optional<Path> kept = waitFor(() -> covers.cover("Music/Found", Optional::empty), covers, "Music/Found");
        assertTrue(kept.isPresent());
        assertEquals(3, Files.size(kept.get()));
        covers.cover("Music/Lost", () -> Optional.of(new MusicCovers.ArtistQuery("Lost")));
        waitFor(() -> Optional.empty(), covers, "Music/Lost");
        assertEquals(Optional.empty(), covers.cover("Music/Lost", () -> Optional.of(new MusicCovers.ArtistQuery("Lost"))));
        assertEquals(2, asked.get());

        MusicCovers again = new MusicCovers(folder.resolve("covers"), query -> {
            asked.incrementAndGet();
            return Optional.empty();
        }, picture -> Optional.empty(), Clock.systemUTC());
        assertEquals(Optional.empty(), again.cover("Music/Lost", () -> Optional.of(new MusicCovers.ArtistQuery("Lost"))));
        assertFalse(again.looking("Music/Lost"), "a miss is remembered across restarts");
        assertEquals(2, asked.get());
    }

    private static Optional<Path> waitFor(java.util.function.Supplier<Optional<Path>> cover, MusicCovers covers, String key) {
        Instant until = Instant.now().plus(Duration.ofSeconds(10));
        while (covers.looking(key) && Instant.now().isBefore(until)) {
            Thread.onSpinWait();
        }
        return cover.get();
    }

    @Test
    @DisplayName("timed lyrics are read line by line, a line sung twice at both moments")
    void lrc() {
        List<MusicLyrics.Line> lines = MusicLyrics.lines("[ar:Someone]\n[00:12.50]First line\n[01:02.00][00:20.00]Chorus\n\n[00:30]");
        assertEquals(List.of(new MusicLyrics.Line(12.5, "First line"), new MusicLyrics.Line(20, "Chorus"),
                new MusicLyrics.Line(30, ""), new MusicLyrics.Line(62, "Chorus")), lines);
    }

    @Test
    @DisplayName("the lyrics taken are this artist's track, timed first, a different recording passed over")
    void bestLyrics() {
        Track track = new Track("Alter Bridge", "Blackbird", Optional.of("Blackbird"), Optional.empty());
        String answers = """
                [
                  {"artistName": "The Beatles", "trackName": "Blackbird", "duration": 138, "plainLyrics": "other"},
                  {"artistName": "Alter Bridge", "trackName": "Blackbird", "duration": 600, "plainLyrics": "live",
                   "syncedLyrics": "[00:01.00]live"},
                  {"artistName": "Alter Bridge", "trackName": "Blackbird", "duration": 478, "plainLyrics": "plain only"},
                  {"artistName": "Alter Bridge", "trackName": "Blackbird", "duration": 479, "plainLyrics": "timed",
                   "syncedLyrics": "[00:01.00]timed"}
                ]""";
        assertEquals(Optional.of("timed"), MusicLyrics.best(answers, track, 478).flatMap(a -> a.nonBlankString("plainLyrics")));
        assertEquals(Optional.empty(), MusicLyrics.best("[]", track, 478));
        assertEquals(Optional.empty(), MusicLyrics.best("{\"error\": 1}", track, 478));
    }
}

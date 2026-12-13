package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MusicFilesTest {

    @TempDir
    Path folder;

    @Test
    @DisplayName("a track's title leaves out its number and extension")
    void titles() {
        assertEquals("Hope", MusicFiles.title("03 - Hope.flac"));
        assertEquals("Hope", MusicFiles.title("3. Hope.mp3"));
        assertEquals("Hope", MusicFiles.title("1-03 Hope.m4a"));
        assertEquals("apocalyptica-worlds collide", MusicFiles.title("01-apocalyptica-worlds_collide.mp3"));
        assertEquals("far away", MusicFiles.title("far away.mp3"));
        assertEquals("1999", MusicFiles.title("1999.mp3"), "a title that is a number stays");
        assertEquals("99 Luftballons", MusicFiles.title("07 - 99 Luftballons.mp3"));
    }

    @Test
    @DisplayName("music files are told by their extension, hidden ones left out")
    void audio() {
        assertTrue(MusicFiles.isAudioFileName("a.MP3"));
        assertTrue(MusicFiles.isAudioFileName("a.flac"));
        assertFalse(MusicFiles.isAudioFileName("a.m3u"));
        assertFalse(MusicFiles.isAudioFileName("cover.jpg"));
        assertFalse(MusicFiles.isAudioFileName("._a.mp3"));
    }

    @Test
    @DisplayName("every track below a folder comes in the listings' order, hidden folders left out")
    void below() throws IOException {
        for (String path : List.of("Artist/Album 10/01 a.mp3", "Artist/Album 2/10 b.mp3", "Artist/Album 2/2 c.mp3",
                "Artist/intro.mp3", "Artist/cover.jpg", "Artist/_hidden/x.mp3")) {
            Path file = folder.resolve(path);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "");
        }
        assertEquals(List.of("Artist/intro.mp3", "Artist/Album 2/2 c.mp3", "Artist/Album 2/10 b.mp3",
                        "Artist/Album 10/01 a.mp3"),
                MusicFiles.below(folder, 8, 100, name -> name.startsWith("_")));
        assertEquals(List.of("Artist/intro.mp3", "Artist/Album 2/2 c.mp3"),
                MusicFiles.below(folder, 8, 2, name -> name.startsWith("_")), "no more than asked");
    }

    @Test
    @DisplayName("an artist or album the folders already name is left out of a track's title")
    void folderNamesLeftOut() {
        assertEquals("worlds collide", MusicFiles.title("01-apocalyptica-worlds_collide.mp3", List.of("Apocalyptica")));
        assertEquals("Hope", MusicFiles.title("03 - AC-DC - Hope.mp3", List.of("Album", "AcDc")));
        assertEquals("Ties That Bind", MusicFiles.title("01 - Ties That Bind.mp3", List.of("2007 - Blackbird", "Alter Bridge")));
        assertEquals("Apocalyptica", MusicFiles.title("05 - Apocalyptica.mp3", List.of("Apocalyptica")),
                "a title that is only the artist's name stays");
    }

    @Test
    @DisplayName("any picture serves as a music folder's cover")
    void anyPicture() {
        assertEquals(Optional.of("Die Antwoord.jpg"),
                MusicFiles.anyPicture(Set.of("01.mp3", "Die Antwoord.jpg", "z.png", "._x.jpg")));
        assertEquals(Optional.empty(), MusicFiles.anyPicture(Set.of("01.mp3")));
    }
}

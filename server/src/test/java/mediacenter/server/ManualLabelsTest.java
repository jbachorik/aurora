package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManualLabelsTest {

    @TempDir
    Path state;

    @Test
    @DisplayName("typed labels are split at commas, trimmed, in lower case and given once")
    void parse() {
        assertEquals(List.of("sea", "grandma's 80th", "boats"), ManualLabels.parse(" Sea, Grandma's  80th; boats,,SEA "));
    }

    @Test
    @DisplayName("a folder's labels are its contents' too, and labels are kept between starts")
    void inheritedAndKept() {
        ManualLabels labels = new ManualLabels(state);
        labels.set("Photos/Malta", List.of("holiday", "sea"));
        labels.set("Photos/Malta/2019/IMG_1.jpg", List.of("Grandma", "sea"));
        assertEquals(List.of("grandma", "sea"), labels.own("Photos/Malta/2019/IMG_1.jpg"));
        assertEquals(List.of("holiday"), labels.inherited("Photos/Malta/2019/IMG_1.jpg"));
        assertEquals(List.of("holiday", "grandma", "sea"), labels.all("Photos/Malta/2019/IMG_1.jpg"));
        assertEquals(List.of(), labels.all("Photos/Maltese/IMG_2.jpg"));

        ManualLabels again = new ManualLabels(state);
        assertEquals(List.of("holiday", "sea"), again.own("Photos/Malta"));
        again.set("Photos/Malta", List.of());
        assertTrue(new ManualLabels(state).own("Photos/Malta").isEmpty());
    }

    @Test
    @DisplayName("a photograph's file name is told where someone wrote words in it, not a camera's numbering")
    void tellingFileName() {
        assertEquals(Optional.of("Abergavenny castle1"), Photos.telling("Abergavenny castle1.JPG"));
        assertEquals(Optional.of("Grandma's 80th"), Photos.telling("Grandma's 80th.jpeg"));
        assertEquals(Optional.empty(), Photos.telling("DSC_0193.JPG"));
        assertEquals(Optional.empty(), Photos.telling("IMG_20190812_101500.jpg"));
        assertEquals(Optional.empty(), Photos.telling("PXL_20230101_120000123.MP.jpg"));
        assertEquals(Optional.empty(), Photos.telling("20190812-101500.heic"));
    }

    @Test
    @DisplayName("labels given by hand reach the playlist's prompt, in braces after the album")
    void inPlaylistPrompt() {
        String prompt = MusicPlaylist.prompt("na vánoce", List.of("Koop/Waltz", "Pink Martini/Joy"),
                album -> Optional.empty(), album -> album.startsWith("Pink") ? List.of("christmas", "family") : List.of());
        assertTrue(prompt.contains("2: Pink Martini / Joy {christmas, family}"), prompt);
        assertTrue(prompt.contains("1: Koop / Waltz\n"), prompt);
    }
}

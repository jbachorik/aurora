package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PhotoNotesLabelsTest {

    @TempDir
    Path folder;

    @Test
    @DisplayName("labels are kept on disk and read back, and their line serves as the photograph's description")
    void kept() {
        Path file = folder.resolve("descriptions.json");
        PhotoNotes notes = new PhotoNotes(file, Optional.empty(), Optional.empty(), photo -> Optional.empty());
        PhotoNotes.Labelled label = new PhotoNotes.Labelled("A dog on a sofa", List.of("dog", "sofa"), 0,
                Optional.of("Brno, Czechia"), 1_600_000_000_000L);
        notes.remember("a.jpg|10|20", label);
        notes.saveLabels();
        PhotoNotes again = new PhotoNotes(file, Optional.empty(), Optional.empty(), photo -> Optional.empty());
        assertTrue(again.labelled("a.jpg|10|20"));
        assertEquals(label, again.labels().get("a.jpg|10|20"));
        assertEquals(Optional.of("A dog on a sofa"), again.written("a.jpg|10|20"));
    }
}

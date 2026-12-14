package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PhotoNotesTest {

    @TempDir
    Path folder;

    private PhotoNotes.Description waitFor(PhotoNotes notes, Path photo, String key) {
        Instant until = Instant.now().plus(Duration.ofSeconds(10));
        PhotoNotes.Description description = notes.description(photo, key, () -> "");
        while (description.describing() && Instant.now().isBefore(until)) {
            Thread.onSpinWait();
            description = notes.description(photo, key, () -> "");
        }
        return description;
    }

    @Test
    @DisplayName("a line is written once, from the small copy, and kept across restarts")
    void describedOnce() throws IOException {
        Path photo = Files.writeString(folder.resolve("a.jpg"), "photo");
        Path copy = Files.writeString(folder.resolve("small.jpg"), "small");
        AtomicInteger asked = new AtomicInteger();
        PhotoNotes.Describer describer = (jpeg, known) -> {
            asked.incrementAndGet();
            return Optional.of("A cat on a sofa, given " + new String(jpeg));
        };
        Path file = folder.resolve("notes/descriptions.json");
        PhotoNotes notes = new PhotoNotes(file, Optional.of(describer), Optional.empty(), path -> Optional.of(copy));
        assertTrue(notes.description(photo, "k", () -> "").describing());
        assertEquals(Optional.of("A cat on a sofa, given small"), waitFor(notes, photo, "k").text());
        assertEquals(Optional.of("A cat on a sofa, given small"), notes.description(photo, "k", () -> "").text());
        assertEquals(1, asked.get());

        PhotoNotes again = new PhotoNotes(file, Optional.of(describer), Optional.empty(), path -> Optional.of(copy));
        assertEquals(Optional.of("A cat on a sofa, given small"), again.description(photo, "k", () -> "").text());
        assertEquals(1, asked.get());
    }

    @Test
    @DisplayName("a photograph the model says nothing about is not asked about again, and none without a model")
    void notDescribed() throws IOException {
        Path photo = Files.writeString(folder.resolve("a.jpg"), "photo");
        AtomicInteger asked = new AtomicInteger();
        PhotoNotes notes = new PhotoNotes(folder.resolve("d.json"), Optional.of((jpeg, known) -> {
            asked.incrementAndGet();
            return Optional.empty();
        }), Optional.empty(), path -> Optional.of(photo));
        PhotoNotes.Description description = waitFor(notes, photo, "k");
        assertEquals(Optional.empty(), description.text());
        assertFalse(notes.description(photo, "k", () -> "").describing());
        assertEquals(1, asked.get());

        PhotoNotes none = new PhotoNotes(folder.resolve("e.json"), Optional.empty(), Optional.empty(), path -> Optional.empty());
        assertFalse(none.description(photo, "k", () -> "").describing());
        assertEquals(Optional.empty(), none.place(photo, "k"));
    }

    @Test
    @DisplayName("the model is told what is known, and a line it leaves empty is kept, not asked for again")
    void toldAndEmpty() throws IOException {
        Path photo = Files.writeString(folder.resolve("a.jpg"), "photo");
        AtomicInteger asked = new AtomicInteger();
        StringBuilder told = new StringBuilder();
        PhotoNotes notes = new PhotoNotes(folder.resolve("f.json"), Optional.of((jpeg, known) -> {
            asked.incrementAndGet();
            told.append(known);
            return Optional.of("");
        }), Optional.empty(), path -> Optional.of(photo));
        PhotoNotes.Description description = waitFor2(notes, photo, "Its folders: Malta 2019");
        assertEquals(Optional.of(""), description.text());
        assertEquals("Its folders: Malta 2019", told.toString());
        notes.description(photo, "k", () -> "");
        assertEquals(1, asked.get());
    }

    @Test
    @DisplayName("photographs labelled before labels said what is known are labelled again, kept meanwhile")
    void labelsVersioned() throws IOException {
        Path file = folder.resolve("cache/descriptions.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file.resolveSibling(PhotoNotes.LABELS_FILE), """
                {"old": {"d": "People smiling", "t": ["people"], "p": 2, "at": 0},
                 "new": {"d": "", "t": ["sea"], "p": 0, "at": 0, "v": %d}}""".formatted(PhotoNotes.LABELS_VERSION));
        PhotoNotes notes = new PhotoNotes(file, Optional.empty(), Optional.empty(), path -> Optional.empty());
        assertFalse(notes.labelled("old"));
        assertTrue(notes.labelled("new"));
        assertEquals(2, notes.labels().size());
        assertEquals(Optional.empty(), notes.written("old"));
        assertEquals(Optional.of(""), notes.written("new"));
    }

    private PhotoNotes.Description waitFor2(PhotoNotes notes, Path photo, String known) {
        Instant until = Instant.now().plus(Duration.ofSeconds(10));
        PhotoNotes.Description description = notes.description(photo, "k", () -> known);
        while (description.describing() && Instant.now().isBefore(until)) {
            Thread.onSpinWait();
            description = notes.description(photo, "k", () -> known);
        }
        return description;
    }
}

package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.function.Function;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue.JsonObject;

class MoodTopicsTest {

    @TempDir
    Path state;

    private static Optional<JsonObject> json(String text) {
        try {
            return Optional.of(Json.parseObject(text));
        } catch (JsonException e) {
            throw new AssertionError(e);
        }
    }

    /** Twenty-five albums, the first twenty calm. */
    private static final List<String> TRACKS = java.util.stream.IntStream.range(0, 25)
            .mapToObj(i -> "Artist " + i + "/Album/01.mp3").toList();

    private static final Function<String, Optional<SmartSoundtrack.Mood>> MOODS = album -> Optional.of(
            new SmartSoundtrack.Mood(List.of(Integer.parseInt(album.split(" |/")[1]) < 20 ? "calm" : "cheerful"),
                    2, List.of("jazz"), "1990s", "English", List.of("evening")));

    /** Photographs: a hundred of the sea, a hundred and fifty of snow. */
    private static Map<Path, PhotoNotes.Labelled> photos() {
        Map<Path, PhotoNotes.Labelled> photos = new HashMap<>();
        for (int i = 0; i < 250; i++) {
            boolean sea = i < 100;
            photos.put(Path.of("photos", i + ".jpg"), new PhotoNotes.Labelled(sea ? "Waves on a beach" : "Snowy hill",
                    List.of(sea ? "beach" : "snow"), 0, Optional.of("Town, " + (sea ? "Seaside" : "Hills")),
                    Instant.parse("2020-07-01T10:00:00Z").toEpochMilli()));
        }
        return photos;
    }

    /** Answers as the model would: topics, then albums or a filter for each request. */
    private static Optional<JsonObject> answer(String prompt, List<String> asked) {
        asked.add(prompt);
        if (prompt.contains("ready-made playlists")) {
            return json("{\"topics\": [{\"title\": \"Quiet evening\", \"request\": \"calm music\"}, "
                    + "{\"title\": \"quiet evening\", \"request\": \"again\"}, "
                    + "{\"title\": \"Tiny\", \"request\": \"one album only\"}, {\"title\": \"No request\"}]}");
        }
        if (prompt.contains("wants a playlist")) {
            return json(prompt.contains("one album only") ? "{\"albums\": [1]}" : "{\"albums\": [1, 2, 3, 4]}");
        }
        if (prompt.contains("ready-made slideshows")) {
            return json("{\"topics\": [{\"title\": \"By the sea\", \"request\": \"the sea\"}, "
                    + "{\"title\": \"Snow\", \"request\": \"snow\"}, {\"title\": \"Cats\", \"request\": \"cats\"}]}");
        }
        String word = prompt.contains("\"the sea\"") ? "beach" : prompt.contains("\"snow\"") ? "snow" : "cat";
        return json("{\"all\": [[\"" + word + "\"]]}");
    }

    private MoodTopics topics(List<String> asked, Map<Path, PhotoNotes.Labelled> photos) {
        SmartSoundtrack.Model model = (prompt, subject) -> answer(prompt, asked);
        return new MoodTopics(state, Optional.of(model),
                new MusicPlaylist(Optional.of(model::answer), new Random(1)),
                new PhotoSearch(Optional.of(model::answer), () -> photos, ZoneOffset.UTC),
                () -> Optional.of(new MoodTopics.Music(TRACKS, MOODS, album -> List.of())), () -> photos,
                ZoneOffset.UTC, Clock.systemUTC(), Duration.ZERO);
    }

    @Test
    @DisplayName("the music's topics: proposed from the labels counted, chosen for, too small ones dropped, kept")
    void music() throws InterruptedException {
        List<String> asked = new ArrayList<>();
        MoodTopics topics = topics(asked, Map.of());
        topics.refreshMusic();
        assertTrue(asked.getFirst().contains("Moods: calm 20, cheerful 5"), asked.getFirst());
        assertEquals(List.of("Quiet evening"), topics.music().stream().map(MoodTopics.MusicTopic::title).toList());
        assertEquals(4, topics.music().getFirst().albums().size());

        MoodTopics read = topics(new ArrayList<>(), Map.of());
        assertEquals(topics.music(), read.music());
        assertEquals("calm music", read.music("Quiet evening").orElseThrow().request());
    }

    @Test
    @DisplayName("the photographs' topics: a filter for each, those finding too few dropped, kept to be read back")
    void photographs() throws InterruptedException {
        List<String> asked = new ArrayList<>();
        Map<Path, PhotoNotes.Labelled> photos = photos();
        MoodTopics topics = topics(asked, photos);
        topics.refreshPhotos();
        assertTrue(asked.getFirst().contains("Tags: snow 150, beach 100"), asked.getFirst());
        assertTrue(asked.getFirst().contains("Countries: Hills 150, Seaside 100"), asked.getFirst());
        assertEquals(List.of("By the sea", "Snow"), topics.photos().stream().map(MoodTopics.PhotoTopic::title)
                .toList());

        MoodTopics read = topics(new ArrayList<>(), photos);
        PhotoSearch search = new PhotoSearch(Optional.empty(), () -> photos, ZoneOffset.UTC);
        assertEquals(100, search.count(read.photos("By the sea").orElseThrow().filter()));
        assertEquals(150, search.find("snow topic", read.photos("Snow").orElseThrow().filter()).size());
    }

    @Test
    @DisplayName("made once enough is labelled, and again only once a quarter more is")
    void due() {
        MoodTopics.Made<String> made = new MoodTopics.Made<>(List.of("topic"), 400, Instant.EPOCH);
        assertFalse(MoodTopics.due(199, MoodTopics.FEWEST_PHOTOS, MoodTopics.Made.none()));
        assertTrue(MoodTopics.due(200, MoodTopics.FEWEST_PHOTOS, MoodTopics.Made.none()));
        assertFalse(MoodTopics.due(499, MoodTopics.FEWEST_PHOTOS, made));
        assertTrue(MoodTopics.due(500, MoodTopics.FEWEST_PHOTOS, made));
    }

    @Test
    @DisplayName("too little labelled: the model is not asked")
    void tooLittle() throws InterruptedException {
        List<String> asked = new ArrayList<>();
        Map<Path, PhotoNotes.Labelled> few = new HashMap<>();
        photos().entrySet().stream().limit(10).forEach(entry -> few.put(entry.getKey(), entry.getValue()));
        topics(asked, few).refreshPhotos();
        assertTrue(asked.isEmpty());
    }
}

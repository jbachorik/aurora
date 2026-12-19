package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.server.SmartSoundtrack.Mood;

class SmartSoundtrackTest {

    @TempDir
    Path folder;

    @Test
    @DisplayName("an answer gives at most three moods from the list, and liveliness from 1 to 5")
    void moods() throws JsonException {
        assertEquals(Optional.of(new Mood(List.of("calm", "dreamy", "nostalgic"), 2)), SmartSoundtrack.mood(
                Json.parseObject("{\"moods\": [\"Calm\", \"spooky\", \"dreamy\", \"nostalgic\", \"epic\"], \"energy\": 2.4}")));
        assertEquals(Optional.of(new Mood(List.of("epic"), 5)),
                SmartSoundtrack.mood(Json.parseObject("{\"moods\": [\"epic\"], \"energy\": 9}")));
        assertEquals(Optional.of(new Mood(List.of("epic"), 3)),
                SmartSoundtrack.mood(Json.parseObject("{\"moods\": [\"epic\"]}")));
        assertEquals(Optional.empty(), SmartSoundtrack.mood(Json.parseObject("{\"moods\": [\"spooky\"], \"energy\": 2}")));
    }

    @Test
    @DisplayName("an answer also gives genres, the decade, the language and occasions from the list")
    void richLabels() throws JsonException {
        SmartSoundtrack.Mood mood = SmartSoundtrack.mood(Json.parseObject("{\"moods\": [\"calm\"], \"energy\": 2, "
                + "\"genres\": [\"Bossa Nova\", \"jazz\"], \"decade\": \"1960s\", \"language\": \"Portuguese\", "
                + "\"occasions\": [\"dinner\", \"brunch\", \"relaxing\"]}")).orElseThrow();
        assertEquals(List.of("bossa nova", "jazz"), mood.genres());
        assertEquals("1960s", mood.decade());
        assertEquals("portuguese", mood.language());
        assertEquals(List.of("dinner", "relaxing"), mood.occasions());
        assertEquals("bossa nova/jazz | 1960s | portuguese | calm; energy 2 | for dinner, relaxing", mood.described());
        assertFalse(SmartSoundtrack.mood(Json.parseObject("{\"moods\": [\"calm\"], \"energy\": 2}"))
                .orElseThrow().rich());
    }

    @Test
    @DisplayName("the albums played share moods with the photographs, none clashing, near in liveliness")
    void choosing() {
        Map<String, List<String>> albums = SmartSoundtrack.albums(List.of(
                "Koop/a.mp3", "Koop/b.mp3", "Metallica/c.mp3", "Nutcracker/d.mp3", "Cafe/e.mp3", "loose.mp3"));
        Map<String, Mood> labels = Map.of(
                "Koop", new Mood(List.of("calm", "dreamy", "nostalgic"), 2),
                "Metallica", new Mood(List.of("dark", "energetic", "epic"), 5),
                "Nutcracker", new Mood(List.of("festive", "cheerful", "playful"), 4),
                "Cafe", new Mood(List.of("calm", "dreamy"), 1));
        List<String> summer = SmartSoundtrack.chosen(new Mood(List.of("cheerful", "playful", "dreamy"), 3), albums,
                album -> Optional.ofNullable(labels.get(album)));
        assertEquals(List.of("Nutcracker/d.mp3", "Koop/a.mp3", "Koop/b.mp3"), summer,
                "Café del Mar is too quiet, Metallica clashes, and nothing is known of the loose track");
        assertEquals(List.of(), SmartSoundtrack.chosen(new Mood(List.of("solemn"), 1), albums,
                album -> Optional.ofNullable(labels.get(album))));
        assertTrue(SmartSoundtrack.clash("calm", "epic"));
        assertTrue(SmartSoundtrack.clash("epic", "calm"));
        assertFalse(SmartSoundtrack.clash("calm", "dreamy"));
    }

    @Test
    @DisplayName("when the photographs were taken is told as months and seasons")
    void when() {
        long july = LocalDate.of(2019, 7, 14).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long august = LocalDate.of(2019, 8, 2).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long march = LocalDate.of(2021, 3, 2).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        assertEquals(Optional.of("July to August 2019, summer"), SmartSoundtrack.when(List.of(august, july, 0L)));
        assertEquals(Optional.of("July 2019, summer"), SmartSoundtrack.when(List.of(july)));
        assertEquals(Optional.of("July 2019 to March 2021, summer and spring"), SmartSoundtrack.when(List.of(march, july)));
        assertEquals(Optional.empty(), SmartSoundtrack.when(List.of()));
    }

    @Test
    @DisplayName("the slideshow's question tells the folder, dates, places and lines")
    void slideshowPrompt() {
        String prompt = SmartSoundtrack.slideshowPrompt(new SmartSoundtrack.Photographs("Photos/Riviera", 40,
                List.of(), List.of("Nice, France"), List.of("Children on a pebble beach")));
        assertTrue(prompt.contains("Folder: Photos/Riviera"));
        assertTrue(prompt.contains("Places: Nice, France"));
        assertTrue(prompt.contains("- Children on a pebble beach"));
        assertEquals(List.of("Nice, France", "Antibes, France"),
                SmartSoundtrack.commonest(List.of("Antibes, France", "Nice, France", "Nice, France")));
    }

    @Test
    @DisplayName("albums are labelled once and kept; a slideshow's music is chosen once the model has answered")
    void labelledAndChosen() throws IOException {
        Path music = folder.resolve("music");
        for (String track : List.of("Koop/Sons of Koop/01 - Koop Island Blues.mp3", "Metallica/Justice/01 - Blackened.mp3")) {
            Files.createDirectories(music.resolve(track).getParent());
            Files.writeString(music.resolve(track), "not really music");
        }
        List<String> tracks = List.of("Koop/Sons of Koop/01 - Koop Island Blues.mp3", "Metallica/Justice/01 - Blackened.mp3");
        AtomicInteger asked = new AtomicInteger();
        SmartSoundtrack.Model model = (prompt, subject) -> {
            asked.incrementAndGet();
            String answer = prompt.contains("Artist: Koop") ? "{\"moods\": [\"calm\", \"dreamy\"], \"energy\": 2}"
                    : prompt.contains("Artist: Metallica") ? "{\"moods\": [\"dark\", \"epic\"], \"energy\": 5}"
                    : "{\"moods\": [\"dreamy\"], \"energy\": 2}";
            try {
                return Optional.of(Json.parseObject(answer));
            } catch (JsonException e) {
                throw new IllegalStateException(e);
            }
        };
        SmartSoundtrack smart = new SmartSoundtrack(folder.resolve("state"), model, Clock.systemUTC());
        smart.label(music, tracks);
        waitUntil(() -> Files.exists(folder.resolve("state").resolve(SmartSoundtrack.FILE)));
        assertEquals(2, smart.labelled());
        assertEquals(2, asked.get());

        SmartSoundtrack.Choice choice;
        Instant until = Instant.now().plus(Duration.ofSeconds(10));
        do {
            choice = smart.choose("Photos/Garden", music, tracks,
                    () -> new SmartSoundtrack.Photographs("Photos/Garden", 3, List.of(), List.of(), List.of()), 5);
        } while (choice.choosing() && Instant.now().isBefore(until));
        assertEquals(List.of("Koop/Sons of Koop/01 - Koop Island Blues.mp3"), choice.tracks());
        assertEquals(Optional.of(new Mood(List.of("dreamy"), 2)), choice.mood());
        assertEquals(3, asked.get());

        SmartSoundtrack again = new SmartSoundtrack(folder.resolve("state"), model, Clock.systemUTC());
        assertEquals(2, again.labelled(), "the labels are kept");
    }

    private static void waitUntil(BooleanSupplier done) {
        Instant until = Instant.now().plus(Duration.ofSeconds(10));
        while (!done.getAsBoolean() && Instant.now().isBefore(until)) {
            Thread.onSpinWait();
        }
    }
}

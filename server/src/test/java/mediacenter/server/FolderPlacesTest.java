package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue.JsonObject;

class FolderPlacesTest {

    private static final Path LIBRARY = Path.of("library");
    private static final String CROATIA = Locale.of("", "HR").getDisplayCountry(Locale.ENGLISH);
    private static final String CZECHIA = Locale.of("", "CZ").getDisplayCountry(Locale.ENGLISH);

    @TempDir
    Path state;

    private final Map<Path, PhotoNotes.Labelled> labels = new HashMap<>();
    private final List<String> prompts = new ArrayList<>();
    private String answer = "{\"folders\": []}";
    private boolean townsReady = true;
    private int looksUntilReady;

    private final FolderPlaces.Gazetteer towns = new FolderPlaces.Gazetteer() {
        @Override
        public boolean ready() {
            if (looksUntilReady > 0 && --looksUntilReady == 0) {
                townsReady = true;
            }
            return townsReady;
        }

        @Override
        public Optional<String> town(String name, String countryCode) {
            return name.equalsIgnoreCase("seaside town") && countryCode.equals("HR")
                    ? Optional.of("Seaside Town") : Optional.empty();
        }
    };

    private FolderPlaces places() {
        return new FolderPlaces(state, Optional.of((prompt, subject) -> {
            prompts.add(prompt);
            try {
                return Optional.of(Json.parseObject(answer));
            } catch (JsonException e) {
                throw new AssertionError(e);
            }
        }), Optional.of(towns), () -> labels,
                folder -> Optional.of(List.of(LIBRARY.relativize(folder).toString().split("[\\\\/]"))),
                Duration.ZERO);
    }

    private void photo(String folder, String name, String place) {
        labels.put(LIBRARY.resolve(folder).resolve(name),
                new PhotoNotes.Labelled("", List.of(), 0, Optional.ofNullable(place), 0));
    }

    @Test
    @DisplayName("most positions agreeing on a town decide it, else on a country; too few decide nothing")
    void positionsAgree() {
        assertEquals(Optional.of("Seaside Town, " + CROATIA), FolderPlaces.agreed(List.of(
                "Seaside Town, " + CROATIA, "Seaside Town, " + CROATIA, "Hill Town, " + CROATIA)));
        assertEquals(Optional.of(CROATIA), FolderPlaces.agreed(List.of(
                "Seaside Town, " + CROATIA, "Hill Town, " + CROATIA, "Bay Town, " + CROATIA, "Lake Town, " + CROATIA)));
        assertEquals(Optional.empty(), FolderPlaces.agreed(List.of(
                "Seaside Town, " + CROATIA, "Hill Town, " + CZECHIA, "Bay Town, " + CROATIA)));
        assertEquals(Optional.empty(), FolderPlaces.agreed(List.of("Seaside Town, " + CROATIA, "Seaside Town, " + CROATIA)));
    }

    @Test
    @DisplayName("a folder's names are read where its photographs do not say, and held to real towns and countries")
    void namesAreRead() throws Exception {
        for (int i = 0; i < 3; i++) {
            photo("Trips/Sunny week", "gps" + i + ".jpg", "Seaside Town, " + CROATIA);
        }
        photo("Trips/2019 seaside town", "a.jpg", null);
        photo("Grandma/Birthday", "b.jpg", null);
        photo("Old camera", "c.jpg", null);
        photo("Made up", "d.jpg", null);
        // In the order the folders are asked: by their paths.
        answer = """
                {"folders": [
                  {"n": 1, "town": "Grandma", "country": "CZ"},
                  {"n": 3, "town": "", "country": "XX"},
                  {"n": 4, "town": "Seaside", "local": "Seaside town", "country": "hr"}
                ]}""";

        assertTrue(places().refresh());

        assertEquals(1, prompts.size(), "the folder its positions decide is not asked about");
        assertTrue(prompts.getFirst().contains("2. Made up\n"), prompts.getFirst());
        assertFalse(prompts.getFirst().contains("Sunny week"));
        FolderPlaces reread = places();
        assertEquals(Optional.of("Seaside Town, " + CROATIA), reread.place(LIBRARY.resolve("Trips/Sunny week")));
        assertEquals(Optional.of("Seaside Town, " + CROATIA), reread.place(LIBRARY.resolve("Trips/2019 seaside town")));
        assertEquals(Optional.of(CZECHIA), reread.place(LIBRARY.resolve("Grandma/Birthday")),
                "a town GeoNames does not have in that country leaves the country");
        assertEquals(Optional.empty(), reread.place(LIBRARY.resolve("Made up")));
        assertEquals(Optional.empty(), reread.place(LIBRARY.resolve("Old camera")));
    }

    @Test
    @DisplayName("a folder decided is not asked about again, until its photographs' positions change")
    void decidedOnce() throws Exception {
        photo("Trips/2019 seaside town", "a.jpg", null);
        FolderPlaces places = places();
        assertTrue(places.refresh());
        assertTrue(places.refresh());
        assertEquals(1, prompts.size());

        for (int i = 0; i < 3; i++) {
            photo("Trips/2019 seaside town", "gps" + i + ".jpg", "Seaside Town, " + CROATIA);
        }
        assertTrue(places.refresh());
        assertEquals(1, prompts.size());
        assertEquals(Optional.of("Seaside Town, " + CROATIA), places.place(LIBRARY.resolve("Trips/2019 seaside town")));
    }

    @Test
    @DisplayName("nothing is asked while the list of towns is still being read; it is waited for a while")
    void waitsForTheTowns() throws Exception {
        photo("Trips/2019 seaside town", "a.jpg", null);
        townsReady = false;

        assertFalse(places().refresh());
        assertEquals(List.of(), prompts);

        looksUntilReady = 3;
        assertTrue(places().refresh());
        assertEquals(1, prompts.size());
    }

    @Test
    @DisplayName("the model's answer says nothing of folders it was not asked about")
    void answersOutOfRangeAreIgnored() throws JsonException {
        Map<Integer, Optional<String>> found = places().places((JsonObject) Json.parse(
                "{\"folders\": [{\"n\": 0, \"country\": \"HR\"}, {\"n\": 3, \"country\": \"HR\"}, {\"n\": 2, \"country\": \"HR\"}]}"),
                2);
        assertEquals(Map.of(1, Optional.of(CROATIA)), found);
    }
}

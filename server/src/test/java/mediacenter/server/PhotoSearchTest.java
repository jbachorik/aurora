package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import mediacenter.json.Json;
import mediacenter.json.JsonException;

class PhotoSearchTest {

    private static final ZoneId UTC = ZoneOffset.UTC;

    private static long day(int year, int month) {
        return LocalDate.of(year, month, 10).atStartOfDay(UTC).toInstant().toEpochMilli();
    }

    private static final PhotoNotes.Labelled BEACH = new PhotoNotes.Labelled("Palm trees on an empty beach",
            List.of("beach", "palm trees", "sea", "sand"), 0, Optional.of("Punta Cana, Dominican Republic"),
            day(2019, 2));
    private static final PhotoNotes.Labelled FAMILY = new PhotoNotes.Labelled("Children playing in the waves",
            List.of("beach", "children", "waves"), 3, Optional.of("Punta Cana, Dominican Republic"), day(2019, 2));
    private static final PhotoNotes.Labelled ALPS = new PhotoNotes.Labelled("Snowy peaks above a lake",
            List.of("mountains", "snow", "lake"), 0, Optional.of("Zermatt, Switzerland"), day(2021, 7));

    private static PhotoSearch.Filter filter(String json) {
        try {
            return PhotoSearch.filter(Json.parseObject(json));
        } catch (JsonException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("sea, Dominicana, no people: the empty beach, not the children in the waves nor the Alps")
    void seaDominicanaNoPeople() {
        PhotoSearch.Filter filter = filter("{\"all\": [[\"sea\", \"ocean\", \"beach\"]], \"none\": [], "
                + "\"places\": [\"Dominican Republic\", \"República Dominicana\"], \"people\": \"none\"}");
        assertTrue(PhotoSearch.matches(filter, Path.of("trip/a.jpg"), BEACH, UTC));
        assertFalse(PhotoSearch.matches(filter, Path.of("trip/b.jpg"), FAMILY, UTC));
        assertFalse(PhotoSearch.matches(filter, Path.of("trip/c.jpg"), ALPS, UTC));
    }

    @Test
    @DisplayName("words match whole words, accents aside: sea is not in season, republica is in República")
    void wholeWords() {
        PhotoNotes.Labelled season = new PhotoNotes.Labelled("Autumn season leaves", List.of("leaves"), 0,
                Optional.empty(), 0);
        PhotoSearch.Filter sea = PhotoSearch.plain("sea");
        assertFalse(PhotoSearch.matches(sea, Path.of("x.jpg"), season, UTC));
        assertTrue(PhotoSearch.matches(PhotoSearch.plain("seas"), Path.of("x.jpg"),
                new PhotoNotes.Labelled("Seas", List.of(), 0, Optional.empty(), 0), UTC));
        assertTrue(PhotoSearch.matches(filter("{\"places\": [\"Republica Dominicana\"]}"), Path.of("x.jpg"),
                new PhotoNotes.Labelled("x", List.of(), 0, Optional.of("Higüey, República Dominicana"), 0), UTC));
    }

    @Test
    @DisplayName("years and months narrow it; folder names count as words")
    void whenAndFolders() {
        assertTrue(PhotoSearch.matches(filter("{\"from\": 2021, \"months\": [6, 7, 8]}"), Path.of("x.jpg"), ALPS, UTC));
        assertFalse(PhotoSearch.matches(filter("{\"to\": 2020}"), Path.of("x.jpg"), ALPS, UTC));
        assertTrue(PhotoSearch.matches(PhotoSearch.plain("wedding"), Path.of("2019 Wedding/x.jpg"), FAMILY, UTC));
    }

    @Test
    @DisplayName("found photographs come in the order they were taken; without the model every word must match")
    void ordered() {
        PhotoSearch search = new PhotoSearch(Optional.empty(), () -> Map.of(Path.of("alps.jpg"), ALPS,
                Path.of("beach.jpg"), BEACH, Path.of("family.jpg"), FAMILY), UTC);
        assertEquals(List.of(Path.of("beach.jpg"), Path.of("family.jpg")), search.find("beach"));
        assertEquals(List.of(Path.of("beach.jpg")), search.find("beach palm"));
    }

    @Test
    @DisplayName("a mood's slideshow is drawn from every match, and shuffled the same way for the same order")
    void shuffledFromAll() {
        Map<Path, PhotoNotes.Labelled> labels = new java.util.HashMap<>();
        for (int i = 0; i < PhotoSearch.MOST + 50; i++) {
            labels.put(Path.of("beach" + i + ".jpg"), new PhotoNotes.Labelled("Beach", List.of("beach"), 0,
                    Optional.empty(), i));
        }
        PhotoSearch search = new PhotoSearch(Optional.empty(), () -> labels, UTC);
        List<Path> all = search.find("\u0000topic beach", PhotoSearch.plain("beach"), Integer.MAX_VALUE);
        assertEquals(PhotoSearch.MOST + 50, all.size());
        assertEquals(PhotoSearch.MOST, search.find("beach").size());

        List<Path> once = TvServer.shuffled(all, 7);
        assertEquals(once, TvServer.shuffled(all, 7));
        assertFalse(once.equals(TvServer.shuffled(all, 8)));
        assertFalse(once.equals(all));
        assertEquals(new java.util.HashSet<>(all), new java.util.HashSet<>(once));
    }

    @Test
    @DisplayName("a filter kept as JSON reads back the same")
    void keptFilter() {
        PhotoSearch.Filter filter = filter("{\"all\": [[\"sea\", \"beach\"], [\"sunset\"]], \"none\": [\"car\"], "
                + "\"places\": [\"Dominican Republic\"], \"people\": \"none\", \"from\": 2018, \"to\": 2020, "
                + "\"months\": [6, 7]}");
        assertEquals(filter, PhotoSearch.filter(PhotoSearch.json(filter)));
    }
}

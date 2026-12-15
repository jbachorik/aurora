package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SeriesShapeTest {

    private static final SeriesEvidence SHELF = evidence("Animation",
            List.of("Lesnye.druzya.S01-16.1969-1986.RUS.BDRip.XviD.AC3.-GROUP"),
            List.of("Moon Kingdom", "Orbit Street", "Gus And Pip", "The Lamplighters"));

    private static final SeriesEvidence SERIES_WITH_SUBTITLES = evidence("Orbit Street",
            List.of("Orbit Street - Season 1", "Orbit Street - Season 2"), List.of("Subs"));

    private static SeriesEvidence evidence(String name, List<String> seasons, List<String> others) {
        return new SeriesEvidence(name, new TreeMap<>(Map.of(1, 16)), List.of("Lesnye.druzya.S01.avi"), seasons, others);
    }

    /** A referee that answers the shape question as told, and records what it was shown. */
    private static final class Answering implements MatchReferee {
        private final Optional<Boolean> answer;
        private final List<String> shown = new ArrayList<>();

        Answering(Optional<Boolean> answer) {
            this.answer = answer;
        }

        @Override
        public Optional<TitleCandidate> choose(String kind, String evidence, List<TitleCandidate> candidates) {
            return Optional.empty();
        }

        @Override
        public Optional<Boolean> isOneSeries(String evidence) {
            shown.add(evidence);
            return answer;
        }
    }

    @Test
    @DisplayName("only a folder with two or more folders inside, not all seasons, is in question")
    void whatIsInQuestion() {
        assertTrue(SeriesShape.inQuestion(SHELF));
        assertTrue(SeriesShape.inQuestion(SERIES_WITH_SUBTITLES));
        assertFalse(SeriesShape.inQuestion(evidence("Gus And Pip", List.of("Season 01", "Season 02"), List.of())));
        assertFalse(SeriesShape.inQuestion(evidence("Shaun The Sheep", List.of(), List.of("Subs"))));
        assertFalse(SeriesShape.inQuestion(new SeriesEvidence("Friends", new TreeMap<>(Map.of(1, 24)), List.of())));
    }

    @Test
    @DisplayName("without a sure answer from the model, more other folders than seasons make a collection")
    void countsWithoutTheModel() {
        assertTrue(SeriesShape.isCollection(SHELF, Optional.empty()));
        assertFalse(SeriesShape.isCollection(SERIES_WITH_SUBTITLES, Optional.empty()));
        assertTrue(SeriesShape.isCollection(SHELF, Optional.of(new Answering(Optional.empty()))));
    }

    @Test
    @DisplayName("a sure answer from the model decides, and it is shown the folders inside")
    void theModelDecides() {
        Answering seriesAfterAll = new Answering(Optional.of(true));
        assertFalse(SeriesShape.isCollection(SHELF, Optional.of(seriesAfterAll)));
        assertTrue(seriesAfterAll.shown.get(0).contains("\"Animation\""));
        assertTrue(seriesAfterAll.shown.get(0).contains("Gus And Pip; Lesnye.druzya"));
        assertTrue(seriesAfterAll.shown.get(0).contains("not its first season"));

        assertTrue(SeriesShape.isCollection(SERIES_WITH_SUBTITLES, Optional.of(new Answering(Optional.of(false)))));
    }

    @Test
    @DisplayName("a folder not in question is never put to the model")
    void asksOnlyWhenInQuestion() {
        Answering referee = new Answering(Optional.of(false));
        assertFalse(SeriesShape.isCollection(
                evidence("Gus And Pip", List.of("Season 01", "Season 02"), List.of()), Optional.of(referee)));
        assertTrue(referee.shown.isEmpty());
    }
}

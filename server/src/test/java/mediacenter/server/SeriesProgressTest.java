package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SeriesProgressTest {

    private static final List<String> EPISODES = List.of("e1", "e2", "e3", "e4", "e5");
    private static final Instant EVENING = Instant.parse("2026-03-01T20:00:00Z");

    /** Nothing left in its last third. */
    private static Optional<Integer> next(List<String> episodes, Map<String, Instant> played, Set<String> watched) {
        return SeriesProgress.next(episodes, played, watched, episode -> false);
    }

    @Test
    @DisplayName("an episode left before its end is the one to go on with")
    void leftBeforeTheEnd() {
        Map<String, Instant> played = Map.of("e1", EVENING, "e2", EVENING.plusSeconds(3000));

        assertEquals(Optional.of(1), next(EPISODES, played, Set.of("e1")));
    }

    @Test
    @DisplayName("after an episode finished comes the first one after it not yet watched")
    void finishedLeadsOn() {
        Map<String, Instant> played = Map.of("e2", EVENING);

        assertEquals(Optional.of(2), next(EPISODES, played, Set.of("e2")));
        assertEquals(Optional.of(4), next(EPISODES, played, Set.of("e2", "e3", "e4")));
    }

    @Test
    @DisplayName("the episode seen last decides, wherever it is in the series")
    void lastSeenDecides() {
        Map<String, Instant> played = Map.of("e4", EVENING, "e1", EVENING.plusSeconds(60));

        assertEquals(Optional.of(1), next(EPISODES, played, Set.of("e1", "e4")));
    }

    @Test
    @DisplayName("without a viewing in the history, it goes on after the last episode marked watched")
    void fromTheMarks() {
        assertEquals(Optional.of(3), next(EPISODES, Map.of("other", EVENING), Set.of("e1", "e3")));
    }

    @Test
    @DisplayName("nothing seen, or nothing left after where it got to, is nothing to continue")
    void nothingToContinue() {
        assertEquals(Optional.empty(), next(EPISODES, Map.of(), Set.of()));
        assertEquals(Optional.empty(), next(EPISODES, Map.of("e5", EVENING), Set.of("e5")));
        assertEquals(Optional.empty(), next(EPISODES, Map.of(), Set.of("e5")));
        assertEquals(Optional.empty(), next(List.<String>of(), Map.of("e1", EVENING), Set.of()));
    }

    @Test
    @DisplayName("an episode left in its last third leads on to the next not watched, or is gone on with at the end")
    void nearlyOverLeadsOn() {
        Map<String, Instant> played = Map.of("e2", EVENING);

        assertEquals(Optional.of(3), SeriesProgress.next(EPISODES, played, Set.of("e3"), "e2"::equals));
        assertEquals(Optional.of(4), SeriesProgress.next(EPISODES, Map.of("e5", EVENING), Set.of(), "e5"::equals));
    }
}

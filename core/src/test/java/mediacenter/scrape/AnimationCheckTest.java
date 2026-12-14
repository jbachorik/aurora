package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AnimationCheckTest {

    private static TitleCandidate film(long id, String name, Optional<Boolean> animated) {
        return new TitleCandidate(id, name, List.of(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), animated);
    }

    private static final TitleCandidate DISNEY = film(11970, "Hercules", Optional.of(true));
    private static final TitleCandidate JOHNSON = film(184315, "Hercules", Optional.of(false));
    private static final TitleCandidate UNKNOWN = film(1, "Hercules", Optional.empty());
    private static final TitleCandidate OTHER = film(2, "Something Else", Optional.of(true));

    @Test
    @DisplayName("with a cartoon and a live-action film in the running, the look keeps the kind it saw")
    void keepsTheKindSeen() {
        AtomicInteger looks = new AtomicInteger();
        List<TitleCandidate> found = List.of(JOHNSON, DISNEY, UNKNOWN);

        assertEquals(List.of(DISNEY, UNKNOWN), AnimationCheck.narrow(found, candidate -> true,
                () -> { looks.incrementAndGet(); return Optional.of(true); }));
        assertEquals(List.of(JOHNSON, UNKNOWN), AnimationCheck.narrow(found, candidate -> true,
                () -> Optional.of(false)));
        assertEquals(found, AnimationCheck.narrow(found, candidate -> true, Optional::empty), "undecided");
        assertEquals(1, looks.get());
    }

    @Test
    @DisplayName("the video is not looked at when the plausible candidates are all of one kind")
    void looksOnlyWhenItMatters() {
        AtomicInteger looks = new AtomicInteger();
        List<TitleCandidate> found = List.of(DISNEY, OTHER, JOHNSON);

        // Only the cartoon is a plausible name for the file: nothing to decide.
        assertEquals(found, AnimationCheck.narrow(found, candidate -> candidate == DISNEY,
                () -> { looks.incrementAndGet(); return Optional.of(false); }));
        assertEquals(0, looks.get());
    }
}

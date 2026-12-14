package mediacenter.scrape;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Whether a video is animated, judged by looking at it.
 *
 * <p>A title often names a cartoon and a live-action film alike: Disney's
 * <em>Hercules</em> and the one with Dwayne Johnson. The database knows which
 * candidate is which; a look at a few frames says which kind the file is.
 */
@FunctionalInterface
public interface AnimationCheck {

    /** Whether the video is animated, or empty when the look of it does not say. */
    Optional<Boolean> isAnimated(Path video);

    /**
     * The candidates of the kind the video is, when the plausible ones are of
     * both kinds; the video is looked at only then. Candidates whose kind is
     * unknown stay. If the look leaves none, or says nothing, all stay.
     *
     * @param plausible which candidates the name could be at all
     * @param look      looks at the video, asked at most once
     */
    static List<TitleCandidate> narrow(List<TitleCandidate> found, Predicate<TitleCandidate> plausible,
            Supplier<Optional<Boolean>> look) {
        List<TitleCandidate> contenders = found.stream().filter(plausible).toList();
        boolean animated = contenders.stream().anyMatch(candidate -> candidate.animated().orElse(false));
        boolean liveAction = contenders.stream().anyMatch(candidate -> !candidate.animated().orElse(true));
        if (!animated || !liveAction) {
            return found;
        }
        Optional<Boolean> seen = look.get();
        if (seen.isEmpty()) {
            return found;
        }
        List<TitleCandidate> kept = found.stream()
                .filter(candidate -> candidate.animated().map(seen.get()::equals).orElse(true))
                .toList();
        return kept.isEmpty() ? found : kept;
    }
}

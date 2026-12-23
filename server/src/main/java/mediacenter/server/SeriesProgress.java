package mediacenter.server;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Where watching a series goes on: the episode to play to continue it.
 *
 * <p>The episode seen last decides. Left before its last third, it is the
 * one to go on with; finished, or left in its last third, the first one after
 * it not yet watched is (and it is gone on with only when nothing follows). Where none of the series is in the history any more, it goes on
 * after the last episode marked watched. A series with nothing seen of it, or
 * with nothing left to see after where it got to, has nothing to continue.
 */
final class SeriesProgress {

    private SeriesProgress() {
    }

    /**
     * @param episodes the series' episodes in the order they are watched
     * @param played   when videos were last played
     * @param watched  the videos marked watched
     * @param nearlyOver whether a video was left in its last third
     * @return the index of the episode to play next
     */
    static <T> Optional<Integer> next(
            List<T> episodes, Map<T, Instant> played, Set<T> watched, Predicate<T> nearlyOver) {
        int last = -1;
        Instant when = null;
        for (int i = 0; i < episodes.size(); i++) {
            Instant seen = played.get(episodes.get(i));
            if (seen != null && (when == null || seen.isAfter(when))) {
                last = i;
                when = seen;
            }
        }
        if (last >= 0 && !watched.contains(episodes.get(last))) {
            if (!nearlyOver.test(episodes.get(last))) {
                return Optional.of(last);
            }
            for (int i = last + 1; i < episodes.size(); i++) {
                if (!watched.contains(episodes.get(i))) {
                    return Optional.of(i);
                }
            }
            return Optional.of(last);
        }
        if (last < 0) {
            for (int i = 0; i < episodes.size(); i++) {
                if (watched.contains(episodes.get(i))) {
                    last = i;
                }
            }
            if (last < 0) {
                return Optional.empty();
            }
        }
        for (int i = last + 1; i < episodes.size(); i++) {
            if (!watched.contains(episodes.get(i))) {
                return Optional.of(i);
            }
        }
        return Optional.empty();
    }
}

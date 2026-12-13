package mediacenter.server;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How far long requests have got, by an id the page chose, so that it can
 * say what it is waiting for: looking through the music, asking the model,
 * finding tempos, n of m. Forgotten a while after they were last told of.
 */
final class Progress {

    private static final Duration KEPT = Duration.ofMinutes(10);

    /** Where one request has got. */
    record Step(String stage, int done, int total, Instant at) {
    }

    private final Map<String, Step> steps = new ConcurrentHashMap<>();

    /** Whether the page's id is one to keep: short, letters and digits. */
    static boolean valid(String id) {
        return id != null && id.matches("[A-Za-z0-9]{1,32}");
    }

    void at(String id, String stage) {
        at(id, stage, 0, 0);
    }

    void at(String id, String stage, int done, int total) {
        if (!valid(id)) {
            return;
        }
        Instant now = Instant.now();
        steps.values().removeIf(step -> step.at().isBefore(now.minus(KEPT)));
        steps.put(id, new Step(stage, done, total, now));
    }

    Optional<Step> of(String id) {
        return Optional.ofNullable(steps.get(id));
    }
}

package mediacenter.scrape;

import java.util.Optional;

/**
 * One episode as the database knows it: where it stands in its series, its
 * name, what it is about, and how long it runs, 0 where that is not known.
 * A double episode the database lists as one runs twice as long.
 */
public record EpisodeDetails(int season, int episode, String name, Optional<String> overview, int runtimeMinutes) {

    public EpisodeDetails {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("An episode must carry a name");
        }
        overview = overview == null ? Optional.empty() : overview.filter(text -> !text.isBlank());
        runtimeMinutes = Math.max(0, runtimeMinutes);
    }

    /** An episode whose length is not known. */
    public EpisodeDetails(int season, int episode, String name, Optional<String> overview) {
        this(season, episode, name, overview, 0);
    }
}

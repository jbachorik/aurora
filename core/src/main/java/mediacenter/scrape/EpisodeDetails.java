package mediacenter.scrape;

import java.util.Optional;

/**
 * One episode as the database knows it: where it stands in its series, its
 * name, and what it is about.
 */
public record EpisodeDetails(int season, int episode, String name, Optional<String> overview) {

    public EpisodeDetails {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("An episode must carry a name");
        }
        overview = overview == null ? Optional.empty() : overview.filter(text -> !text.isBlank());
    }
}

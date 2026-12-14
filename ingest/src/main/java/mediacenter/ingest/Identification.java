package mediacenter.ingest;

import java.util.Optional;

import mediacenter.scrape.EpisodeTags.SeasonEpisode;

/**
 * What a downloaded file was worked out to be.
 *
 * @param kind      a series episode or a film
 * @param title     the title, as cleanly as it could be read
 * @param year      the release year, where the name or the database gave one
 * @param episode   which episode, for a series
 * @param confirmed whether a metadata database recognised the title
 * @param source    how the title was arrived at, for the report
 */
record Identification(
        Kind kind,
        String title,
        Optional<Integer> year,
        Optional<SeasonEpisode> episode,
        boolean confirmed,
        String source) {

    enum Kind { SERIES, MOVIE }

    /** One line for a person. */
    String describe() {
        StringBuilder text = new StringBuilder();
        text.append(kind == Kind.SERIES ? "series" : "film").append(" \"").append(title).append('"');
        year.ifPresent(value -> text.append(" (").append(value).append(')'));
        episode.ifPresent(tag -> text.append(String.format(" S%02dE%02d", tag.season(), tag.episode())));
        text.append("  [").append(source).append(confirmed ? ", confirmed" : ", not confirmed").append(']');
        return text.toString();
    }
}

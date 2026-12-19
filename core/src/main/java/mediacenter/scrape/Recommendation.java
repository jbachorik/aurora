package mediacenter.scrape;

import java.util.Optional;

/**
 * A title a metadata database recommends to those who liked another: what
 * is worth showing of it, and how well it is liked, which tells a film
 * people remember from one that was merely new.
 *
 * @param id            the database's id for it
 * @param title         its name, in English where the database has one
 * @param originalTitle its name as it was released, where that is another
 * @param overview      what it is about
 * @param posterUrl     where its poster can be shown from
 * @param rating        the average of its votes, out of ten
 * @param votes         how many voted, which says how much the rating means
 * @param language      the language it was made in, as "en" or "da"
 */
public record Recommendation(
        long id,
        String title,
        Optional<String> originalTitle,
        Optional<Integer> year,
        Optional<String> overview,
        Optional<String> posterUrl,
        double rating,
        long votes,
        Optional<String> language) {

    public Recommendation {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("A recommendation must carry a title");
        }
        originalTitle = originalTitle == null ? Optional.empty()
                : originalTitle.filter(original -> !original.isBlank() && !original.equals(title));
        year = year == null ? Optional.empty() : year;
        overview = overview == null ? Optional.empty() : overview;
        posterUrl = posterUrl == null ? Optional.empty() : posterUrl;
        language = language == null ? Optional.empty() : language;
    }
}

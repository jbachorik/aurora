package mediacenter.scrape;

import java.util.List;
import java.util.Optional;

/**
 * One series or film a metadata provider offered for a search — as much of it
 * as the match needs, in the same shape whichever database answered. The id
 * means something only to the provider that issued it.
 */
public record TitleCandidate(
        long id,
        String name,
        List<String> aliases,
        Optional<Integer> year,
        Optional<String> overview,
        Optional<String> status,
        Optional<String> posterUrl,
        Optional<String> originalName,
        Optional<Boolean> animated) {

    public TitleCandidate {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("A title candidate must carry a name");
        }
        aliases = aliases == null ? List.of() : List.copyOf(aliases);
        year = year == null ? Optional.empty() : year;
        overview = overview == null ? Optional.empty() : overview;
        status = status == null ? Optional.empty() : status;
        posterUrl = posterUrl == null ? Optional.empty() : posterUrl;
        // Kept only where it says something the name does not.
        originalName = originalName == null ? Optional.empty()
                : originalName.filter(original -> !original.isBlank() && !original.equals(name));
        animated = animated == null ? Optional.empty() : animated;
    }

    /** A candidate whose database does not say whether it is animated. */
    public TitleCandidate(long id, String name, List<String> aliases, Optional<Integer> year,
            Optional<String> overview, Optional<String> status, Optional<String> posterUrl,
            Optional<String> originalName) {
        this(id, name, aliases, year, overview, status, posterUrl, originalName, Optional.empty());
    }

    /** A candidate whose database gives no title in its original language. */
    public TitleCandidate(long id, String name, List<String> aliases, Optional<Integer> year,
            Optional<String> overview, Optional<String> status, Optional<String> posterUrl) {
        this(id, name, aliases, year, overview, status, posterUrl, Optional.empty());
    }
}

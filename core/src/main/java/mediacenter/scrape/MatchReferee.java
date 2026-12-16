package mediacenter.scrape;

import java.util.List;
import java.util.Optional;

/**
 * A second opinion for a title the matcher would not settle: given what the
 * folder shows and the database's candidates, which one it is, if one
 * clearly is. Asked only after the matcher declined, so it can add matches
 * but never overturn one.
 */
public interface MatchReferee {

    /**
     * @param kind       "series" or "film"
     * @param evidence   what the folder shows, as a person would describe it
     * @param candidates the database's candidates, best ranked first
     * @return the candidate the evidence describes, or empty when none clearly is
     */
    Optional<TitleCandidate> choose(String kind, String evidence, List<TitleCandidate> candidates);

    /**
     * Whether a folder on a shelf of series is one series — its seasons,
     * parts and extras — or a collection grouping different titles.
     *
     * @param evidence the folder's name and what is inside it, as a person would describe it
     * @return true for one series, false for a collection, empty when the
     *         referee is not sure or cannot be asked
     */
    default Optional<Boolean> isOneSeries(String evidence) {
        return Optional.empty();
    }
}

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
}

package mediacenter.scrape;

import java.util.Collections;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * What a series folder says about itself, read entirely from disk.
 *
 * <p>This is everything the scraper knows before it asks anyone: the folder's
 * own name, how many episodes each season holds, and a few episode file names
 * verbatim. The name seeds the title guess; the counts and samples are the
 * cross-check — a candidate series whose seasons cannot contain what is on
 * disk is not this series, however similar its title reads.
 *
 * <p>The folders inside are kept by name too: those read as seasons, and the
 * others. A folder whose folders are mostly other titles is a shelf that
 * groups series, not a series, whatever one of them happens to be called.
 */
public record SeriesEvidence(
        String folderName,
        SortedMap<Integer, Integer> episodesPerSeason,
        List<String> sampleEpisodeNames,
        List<String> seasonFolders,
        List<String> otherFolders) {

    /** Evidence with no folders inside: a flat folder of episodes. */
    public SeriesEvidence(String folderName, SortedMap<Integer, Integer> episodesPerSeason,
            List<String> sampleEpisodeNames) {
        this(folderName, episodesPerSeason, sampleEpisodeNames, List.of(), List.of());
    }

    public SeriesEvidence {
        if (folderName == null || folderName.isBlank()) {
            throw new IllegalArgumentException("Series folder name must not be blank");
        }
        episodesPerSeason = Collections.unmodifiableSortedMap(
                new TreeMap<>(episodesPerSeason == null ? new TreeMap<>() : episodesPerSeason));
        sampleEpisodeNames = sampleEpisodeNames == null ? List.of() : List.copyOf(sampleEpisodeNames);
        seasonFolders = seasonFolders == null ? List.of() : List.copyOf(seasonFolders);
        otherFolders = otherFolders == null ? List.of() : List.copyOf(otherFolders);
    }

    /** How many episodes the folder holds across all its seasons. */
    public int totalEpisodes() {
        return episodesPerSeason.values().stream().mapToInt(Integer::intValue).sum();
    }
}

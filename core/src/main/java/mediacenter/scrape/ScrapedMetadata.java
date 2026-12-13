package mediacenter.scrape;

import java.time.Instant;
import java.util.Optional;

/**
 * What the scraper found out about a series or a film — the part worth keeping.
 * The same facts serve both; which kind of thing they describe is said by the
 * file the {@link ScrapedMetadataStore} keeps them in.
 *
 * <p>Lives in the title's own folder, next to what it describes. That is the
 * whole persistence story: no database, nothing to migrate, and the metadata
 * travels with the folder wherever the NAS moves it. Any machine that can see
 * the share sees the answer.
 */
public record ScrapedMetadata(
        String provider,
        long providerId,
        String title,
        Optional<Integer> year,
        Optional<String> overview,
        Optional<String> status,
        String scrapedFromFolderName,
        Instant scrapedAt,
        Optional<Integer> diskEpisodeCount,
        Optional<String> originalTitle) {

    public ScrapedMetadata {
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException("Scraped metadata must name the database it came from");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("Scraped metadata must carry a title");
        }
        if (scrapedFromFolderName == null || scrapedFromFolderName.isBlank()) {
            throw new IllegalArgumentException("Scraped metadata must name the folder it was scraped from");
        }
        if (scrapedAt == null) {
            throw new IllegalArgumentException("Scraped metadata must carry its scrape time");
        }
        year = year == null ? Optional.empty() : year;
        overview = overview == null ? Optional.empty() : overview;
        status = status == null ? Optional.empty() : status;
        diskEpisodeCount = diskEpisodeCount == null ? Optional.empty() : diskEpisodeCount;
        originalTitle = originalTitle == null ? Optional.empty()
                : originalTitle.filter(original -> !original.isBlank() && !original.equals(title));
    }

    /** Metadata with no title in the original language beside the English one. */
    public ScrapedMetadata(
            String provider, long providerId, String title, Optional<Integer> year,
            Optional<String> overview, Optional<String> status, String scrapedFromFolderName,
            Instant scrapedAt, Optional<Integer> diskEpisodeCount) {
        this(provider, providerId, title, year, overview, status, scrapedFromFolderName, scrapedAt,
                diskEpisodeCount, Optional.empty());
    }

    /**
     * The name to show: a title in another language as it was released, its
     * English title after it — "Быстрее, чем кролики (Faster Than Rabbits)";
     * an English title alone.
     */
    public String displayTitle() {
        return originalTitle.map(original -> original + " (" + title + ")").orElse(title);
    }

    /** The same facts with the title in the original language beside them. */
    public ScrapedMetadata withOriginalTitle(Optional<String> original) {
        return new ScrapedMetadata(provider, providerId, title, year, overview, status, scrapedFromFolderName,
                scrapedAt, diskEpisodeCount, original);
    }

    /**
     * Convenience for a film, or for code written before a series folder's own
     * episode count was worth keeping: no shape to compare against later, so
     * an incremental re-scrape never has grounds to trigger for it.
     */
    public ScrapedMetadata(
            String provider, long providerId, String title, Optional<Integer> year,
            Optional<String> overview, Optional<String> status, String scrapedFromFolderName,
            Instant scrapedAt) {
        this(provider, providerId, title, year, overview, status, scrapedFromFolderName, scrapedAt,
                Optional.empty());
    }
}

package mediacenter.scrape;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import mediacenter.media.DisplayNames;
import mediacenter.media.VideoFiles;

/**
 * One series folder, start to finish: read the evidence, guess the title, ask
 * the metadata provider, cross-check, and write what was learned into the
 * folder itself.
 *
 * <p>The pipeline degrades a step at a time rather than failing whole. No
 * Ollama? The cleaned folder name is the search term. No episode data for a
 * candidate? The title carries the match alone. No confident match at all?
 * Nothing is written, and the next run gets to try again with nothing lost.
 *
 * <p>What is written keeps the total episode count on disk at scrape time
 * alongside the identification — {@link ScrapeService}'s one way of telling,
 * without asking anybody, that a season has arrived since and this folder is
 * worth a second conversation.
 *
 * <p>Blocking throughout — network twice over and a share in between — so it
 * runs where {@link ScrapeService} puts it, never on the JavaFX thread.
 */
public final class SeriesScraper {

    private static final Logger LOG = Logger.getLogger(SeriesScraper.class.getName());

    /**
     * How many search results are worth the episode lookups the cross-check
     * costs. The provider ranks its results; past the first few, a candidate
     * that still wins on title similarity has not appeared yet.
     */
    private static final int CANDIDATES_TO_CHECK = 3;

    private final SeriesEvidenceCollector evidenceCollector;
    private final Optional<OllamaTitleService> titleService;
    private final MetadataProvider provider;
    private final ScrapedMetadataStore store;
    private final PosterDownloader posters;
    private final Optional<MatchReferee> referee;
    private final Optional<AnimationCheck> animation;

    public SeriesScraper(
            SeriesEvidenceCollector evidenceCollector,
            Optional<OllamaTitleService> titleService,
            MetadataProvider provider,
            ScrapedMetadataStore store,
            PosterDownloader posters) {
        this(evidenceCollector, titleService, provider, store, posters, Optional.empty());
    }

    /** @param referee asked when the matcher settles on no candidate */
    public SeriesScraper(
            SeriesEvidenceCollector evidenceCollector,
            Optional<OllamaTitleService> titleService,
            MetadataProvider provider,
            ScrapedMetadataStore store,
            PosterDownloader posters,
            Optional<MatchReferee> referee) {
        this(evidenceCollector, titleService, provider, store, posters, referee, Optional.empty());
    }

    /**
     * @param animation looks at the video when the title names both a cartoon
     *                  and a live-action film
     */
    public SeriesScraper(
            SeriesEvidenceCollector evidenceCollector,
            Optional<OllamaTitleService> titleService,
            MetadataProvider provider,
            ScrapedMetadataStore store,
            PosterDownloader posters,
            Optional<MatchReferee> referee,
            Optional<AnimationCheck> animation) {
        this.evidenceCollector = evidenceCollector;
        this.titleService = titleService;
        this.provider = provider;
        this.store = store;
        this.posters = posters;
        this.referee = referee;
        this.animation = animation;
    }

    /**
     * Scrapes one folder, writing {@code aurora-series.json} — and a poster,
     * where the folder has none — on success.
     *
     * @return the stored metadata, or empty when the folder is not a series or
     *         no candidate earned the match
     */
    public Optional<ScrapedMetadata> scrape(Path seriesFolder) {
        Optional<SeriesEvidence> collected = evidenceCollector.collect(seriesFolder);
        if (collected.isEmpty()) {
            return Optional.empty();
        }
        SeriesEvidence evidence = collected.get();
        if (SeriesShape.isCollection(evidence, referee)) {
            LOG.log(Level.INFO, () -> "\"" + evidence.folderName() + "\" groups other titles; it is not a series");
            forgetUnlessCorrected(store, seriesFolder);
            return Optional.empty();
        }

        Optional<TitleGuess> guess = titleService.flatMap(service -> service.guessTitle(evidence));
        guess.ifPresent(titleGuess -> LOG.log(Level.FINE, () -> "Ollama reads \"" + evidence.folderName()
                + "\" as \"" + titleGuess.title() + "\""));

        // The model's title is the better search term when it exists; the folder
        // name — cleaned the way the UI cleans it — is the term that always exists.
        String fallbackQuery = DisplayNames.forDirectory(seriesFolder);
        List<TitleCandidate> found = guess
                .map(titleGuess -> provider.searchSeries(titleGuess.title()))
                .filter(results -> !results.isEmpty())
                .orElseGet(() -> provider.searchSeries(fallbackQuery));
        if (found.isEmpty()) {
            LOG.log(Level.INFO, () -> provider.name() + " has nothing for \"" + evidence.folderName() + "\"");
            return Optional.empty();
        }

        // A cartoon and a live-action series of the same name: a look at an
        // episode says which kind it is.
        found = AnimationCheck.narrow(found,
                candidate -> SeriesMatcher.titleScore(candidate, guess, evidence.folderName())
                        >= SeriesMatcher.MINIMUM_TITLE_SCORE,
                () -> animation.flatMap(check -> anEpisode(seriesFolder).flatMap(check::isAnimated)));

        // The cross-check the whole feature is named for: each leading candidate's
        // aired episodes per season, so a same-named series of the wrong shape loses.
        List<SeriesMatcher.Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < found.size(); i++) {
            TitleCandidate candidate = found.get(i);
            candidates.add(new SeriesMatcher.Candidate(
                    candidate,
                    i < CANDIDATES_TO_CHECK
                            ? provider.episodesPerSeason(candidate.id())
                            : Optional.empty()));
        }

        Optional<TitleCandidate> match = SeriesMatcher.pick(evidence, guess, candidates);
        if (match.isEmpty() && referee.isPresent()) {
            match = referee.get().choose("series", describe(evidence, guess), found);
            match.ifPresent(chosen -> LOG.log(Level.INFO, () -> "The decision model settled \""
                    + evidence.folderName() + "\" as \"" + chosen.name() + "\""));
        }
        if (match.isEmpty()) {
            LOG.log(Level.INFO, () -> "No " + provider.name() + " candidate earned \"" + evidence.folderName() + "\"");
            return Optional.empty();
        }

        TitleCandidate series = match.get();
        ScrapedMetadata metadata = new ScrapedMetadata(
                provider.name(),
                series.id(),
                series.name(),
                series.year(),
                series.overview(),
                series.status(),
                evidence.folderName(),
                Instant.now(),
                Optional.of(evidence.totalEpisodes()),
                series.originalName());
        if (!store.save(seriesFolder, metadata)) {
            return Optional.empty();
        }
        series.posterUrl().ifPresent(url -> posters.downloadIfMissing(seriesFolder, url));
        LOG.log(Level.INFO, () -> "Identified \"" + evidence.folderName() + "\" as \""
                + series.name() + "\" (" + provider.name() + " " + series.id() + ")");
        return Optional.of(metadata);
    }

    /**
     * Drops what an earlier scrape recorded for a folder now known not to be
     * a series, unless somebody corrected the record by hand since.
     */
    static void forgetUnlessCorrected(ScrapedMetadataStore store, Path folder) {
        store.load(folder)
                .filter(onRecord -> !store.handEditedSince(folder, onRecord))
                .ifPresent(onRecord -> {
                    store.forget(folder);
                    LOG.log(Level.INFO, () -> "Forgot \"" + onRecord.title() + "\" for " + folder);
                });
    }

    /** The first video in the folder or one of its season folders, for a look at it. */
    private static Optional<Path> anEpisode(Path seriesFolder) {
        try (Stream<Path> files = Files.walk(seriesFolder, 2)) {
            return files.filter(path -> VideoFiles.isVideoFileName(path.getFileName().toString()))
                    .filter(Files::isRegularFile)
                    .sorted()
                    .findFirst();
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** What the folder shows, for the referee. */
    static String describe(SeriesEvidence evidence, Optional<TitleGuess> guess) {
        StringBuilder text = new StringBuilder("A folder of video files named \"")
                .append(evidence.folderName()).append("\".");
        if (!evidence.episodesPerSeason().isEmpty()) {
            text.append(" Episodes on disk:");
            evidence.episodesPerSeason().forEach((season, count) ->
                    text.append(" season ").append(season).append(": ").append(count).append(','));
            text.setLength(text.length() - 1);
            text.append('.');
        }
        if (!evidence.sampleEpisodeNames().isEmpty()) {
            text.append(" Some of the files: ").append(String.join("; ", evidence.sampleEpisodeNames())).append('.');
        }
        guess.ifPresent(titleGuess -> text.append(" Read as the title \"").append(titleGuess.title()).append("\"."));
        text.append(' ').append(NamingConventions.SERIES_BRIEFLY);
        return text.toString();
    }
}

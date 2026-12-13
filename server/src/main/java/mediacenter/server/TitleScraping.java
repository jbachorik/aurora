package mediacenter.server;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import mediacenter.config.ScraperSettings;
import mediacenter.config.TvSettings;
import mediacenter.config.TvSettings.Scraping;
import mediacenter.media.EpisodeOrder;
import mediacenter.media.MediaRootType;
import mediacenter.scrape.AnimationCheck;
import mediacenter.scrape.EpisodeDetails;
import mediacenter.scrape.EpisodeTags;
import mediacenter.scrape.JevMatchReferee;
import mediacenter.scrape.MatchReferee;
import mediacenter.scrape.MediaDurationProbe;
import mediacenter.scrape.ScrapeLocations;
import mediacenter.scrape.ScrapeService;
import mediacenter.scrape.ScrapedMetadata;
import mediacenter.scrape.SeriesEvidenceCollector;
import mediacenter.scrape.TmdbClient;
import mediacenter.scrape.UsageLedger;
import mediacenter.scrape.VisionAnimationCheck;

/**
 * Titles and posters for the folders of TV and movie roots, found the way the
 * media center finds them, but kept in the state folder: the media is only
 * ever read, and no file is moved.
 *
 * <p>Folders are offered as they are listed, as the media center offers the
 * folders on screen; one already identified costs a small local read.
 */
final class TitleScraping implements AutoCloseable {

    /** Under the state folder: one small folder per title. */
    static final String FOLDER_NAME = "scraped";

    /** Where seasons' episodes are kept, inside the scraped folder. */
    static final String EPISODES_FOLDER = "episodes";

    /** The models' use, beside the scraped folder in the state folder. */
    static final String USAGE_FILE = "model-usage.json";

    /** The database whose series ids the episode guide can look up. */
    private static final String TMDB = "TMDB";

    private final Scraping settings;
    private final ScrapeLocations.InFolder locations;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScrapeService service;
    private final EpisodeGuide episodes;
    private final UsageLedger usage;

    /**
     * @param durations how long a film runs, which tells a film from its
     *                  remake, a short or a special of the same name
     * @param frames    stills from a video, for telling a cartoon from a
     *                  live-action film of the same name
     */
    TitleScraping(TvSettings settings, MediaDurationProbe durations, VisionAnimationCheck.FrameSource frames) {
        this.settings = settings.scraping();
        this.locations = ScrapeLocations.inFolder(settings.stateDirectory().resolve(FOLDER_NAME));
        this.usage = new UsageLedger(settings.stateDirectory().resolve(USAGE_FILE));
        this.service = new ScrapeService(
                () -> this.settings.services().withEnabled(this.settings.enabled()),
                executor,
                Runnable::run,
                durations,
                // Never called: the server does not tidy loose films into folders.
                (from, to) -> { },
                locations,
                this::referee,
                () -> animationCheck(frames),
                usage);
        Optional<TmdbClient> tmdb = this.settings.services().tmdbApiKey().map(TmdbClient::new);
        this.episodes = new EpisodeGuide(settings.stateDirectory().resolve(FOLDER_NAME).resolve(EPISODES_FOLDER),
                (series, season) -> tmdb.flatMap(client -> client.seasonEpisodes(series, season)), executor);
    }

    /**
     * An episode's name and story, for a video in a series TMDB identified:
     * the series is its folder, or for a season folder, the folder above.
     */
    Optional<EpisodeDetails> episode(MediaRootType rootType, Path video) {
        Path folder = video.getParent();
        if (rootType != MediaRootType.TV || folder == null || folder.getFileName() == null) {
            return Optional.empty();
        }
        String name = video.getFileName().toString();
        Optional<EpisodeOrder.Position> position = EpisodeOrder.position(name);
        if (position.isEmpty()) {
            return Optional.empty();
        }
        int season = position.get().season();
        Optional<ScrapedMetadata> series = folder(rootType, folder);
        if (series.isEmpty() && folder.getParent() != null) {
            series = folder(rootType, folder.getParent());
            // In "Season 3", a file that names only its episode is in the third.
            Optional<Integer> folderSeason = SeriesEvidenceCollector.seasonWithin(folder.getFileName().toString());
            if (folderSeason.isPresent() && EpisodeTags.parse(name).isEmpty() && season == 1) {
                season = folderSeason.get();
            }
        }
        int inSeason = season;
        return series.filter(known -> known.provider().equals(TMDB))
                .flatMap(known -> episodes.episode(known.providerId(), inSeason, position.get().episode()));
    }

    /** Offers a folder of a root to be identified, if the root says what its folders hold. */
    void offer(MediaRootType rootType, Path folder) {
        if (!settings.ready()) {
            return;
        }
        switch (rootType) {
            case TV -> service.scrapeSeriesIfNeeded(folder);
            case MOVIES -> service.scrapeMovieIfNeeded(folder);
            case GENERAL -> { }
        }
    }

    /** What was learned about a folder, if anything. */
    Optional<ScrapedMetadata> folder(MediaRootType rootType, Path folder) {
        return switch (rootType) {
            case TV -> service.seriesStore().load(folder);
            case MOVIES -> service.movieStore().load(folder);
            case GENERAL -> Optional.empty();
        };
    }

    /** What was learned about one film sharing its folder with others, if anything. */
    Optional<ScrapedMetadata> video(MediaRootType rootType, Path videoFile) {
        return rootType == MediaRootType.MOVIES ? service.movieStore().loadForVideo(videoFile) : Optional.empty();
    }

    /** The poster fetched for a folder or a video, if one was. */
    Optional<Path> poster(Path subject) {
        return locations.poster(subject);
    }

    /** The look at a video's frames, where Ollama is set up to be asked. */
    private Optional<AnimationCheck> animationCheck(VisionAnimationCheck.FrameSource frames) {
        ScraperSettings services = settings.services();
        if (!services.ollamaConfigured()) {
            return Optional.empty();
        }
        return Optional.of(new VisionAnimationCheck(services.ollamaEndpoint(), services.ollamaApiKey(),
                settings.ollamaVisionModel(), frames, usage));
    }

    private Optional<MatchReferee> referee() {
        return settings.jevApiKey().map(key ->
                new JevMatchReferee(settings.jevEndpoint(), key, settings.jevModel(), JevMatchReferee.DEFAULT_THRESHOLD,
                        usage));
    }

    /** The models' use since counting began. */
    UsageLedger usage() {
        return usage;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}

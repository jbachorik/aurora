package mediacenter.server;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
import mediacenter.scrape.OllamaTitleService;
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

    /** Where series' videos lined up with TMDB's episodes are kept, inside the scraped folder. */
    static final String ALIGNMENTS_FOLDER = "alignments";

    /** The models' use, beside the scraped folder in the state folder. */
    static final String USAGE_FILE = "model-usage.json";

    /** The database whose series ids the episode guide can look up. */
    private static final String TMDB = "TMDB";

    private final Scraping settings;
    private final ScrapeLocations.InFolder locations;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScrapeService service;
    private final EpisodeGuide episodes;
    private final SeriesAlignment alignments;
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
        // A TV shelf's folder of films ("Tales: the anthology") has its films identified.
        service.identifyFilmsOnSeriesShelves();
        Optional<TmdbClient> tmdb = this.settings.services().tmdbApiKey().map(TmdbClient::new);
        this.episodes = new EpisodeGuide(settings.stateDirectory().resolve(FOLDER_NAME).resolve(EPISODES_FOLDER),
                (series, season) -> tmdb.flatMap(client -> client.namedSeasonEpisodes(series, season)),
                series -> tmdb.flatMap(client -> client.episodesPerSeason(series)), executor);
        this.alignments = new SeriesAlignment(
                settings.stateDirectory().resolve(FOLDER_NAME).resolve(ALIGNMENTS_FOLDER),
                episodes, executor, this::judge);
    }

    /**
     * What is known of an episode: where its name says it stands, the
     * episodes the guide confirmed (two for a double episode), and the
     * series' titles, whose echo at the front of a name says nothing.
     */
    record EpisodeLookup(Optional<EpisodeOrder.Position> position, List<EpisodeDetails> found,
            List<String> seriesTitles) {

        static final EpisodeLookup NONE = new EpisodeLookup(Optional.empty(), List.of(), List.of());
    }

    /** How far above a video its series folder may be: series, season, and a disc or part folder. */
    private static final int SERIES_DEPTH = 3;

    /**
     * An episode's name and story, for a video in a series TMDB identified:
     * the series is the nearest folder above that was identified, the season
     * the nearest folder between that names one.
     */
    EpisodeLookup episode(MediaRootType rootType, Path video) {
        if (rootType != MediaRootType.TV) {
            return EpisodeLookup.NONE;
        }
        Optional<ScrapedMetadata> series = Optional.empty();
        Optional<Integer> folderSeason = Optional.empty();
        Path seriesFolder = null;
        Path folder = video.getParent();
        for (int depth = 0; depth < SERIES_DEPTH && folder != null && folder.getFileName() != null; depth++) {
            Optional<Integer> named = SeriesEvidenceCollector.seasonWithin(folder.getFileName().toString());
            series = service.seriesStore().load(folder);
            if (series.isPresent()) {
                // A season folder identified as a series of its own gives way
                // to the series above it, and its season counts.
                Optional<ScrapedMetadata> above = folder.getParent() == null ? Optional.empty()
                        : service.seriesStore().load(folder.getParent());
                seriesFolder = folder;
                if (named.isPresent() && above.isPresent()) {
                    series = above;
                    seriesFolder = folder.getParent();
                    folderSeason = folderSeason.or(() -> named);
                }
                break;
            }
            folderSeason = folderSeason.or(() -> named);
            folder = folder.getParent();
        }
        String name = video.getFileName().toString();
        List<EpisodeOrder.Position> positions = EpisodeReading.positions(name, folderSeason);
        Optional<EpisodeOrder.Position> best = positions.stream().findFirst();
        if (series.isEmpty()) {
            return new EpisodeLookup(best, List.of(), List.of());
        }
        List<String> titles = new ArrayList<>();
        titles.add(series.get().title());
        series.get().originalTitle().ifPresent(titles::add);
        if (!series.get().provider().equals(TMDB)) {
            return new EpisodeLookup(best, List.of(), titles);
        }
        long id = series.get().providerId();
        // The series lined up as a whole knows better than one name: it may
        // have found the disk numbering TMDB's seasons differently.
        Path inSeries = seriesFolder;
        Optional<EpisodeDetails> aligned = alignments.placed(inSeries, video)
                .flatMap(place -> episodes.episode(id, place[0], place[1])
                        // The second half of a double TMDB lists as one.
                        .map(details -> place[2] == 2
                                ? new EpisodeDetails(details.season(), details.episode(), details.name() + " (2)",
                                        details.overview(), details.runtimeMinutes())
                                : details));
        if (aligned.isPresent()) {
            return new EpisodeLookup(
                    Optional.of(new EpisodeOrder.Position(aligned.get().season(), aligned.get().episode())),
                    List.of(aligned.get()), titles);
        }
        Optional<EpisodeLookup> own = ownReading(id, name, folderSeason, titles);
        if (own.isPresent()) {
            return own.get();
        }
        alignments.request(inSeries, id, (other, season) ->
                ownReading(id, other.getFileName().toString(), season, titles)
                        .flatMap(EpisodeLookup::position)
                        .map(position -> new int[] {position.season(), position.episode()}));
        return new EpisodeLookup(best, List.of(), titles);
    }

    /** The episode a video's own name finds in the guide, if it finds one. */
    private Optional<EpisodeLookup> ownReading(long id, String name, Optional<Integer> folderSeason,
            List<String> titles) {
        for (EpisodeOrder.Position position : EpisodeReading.positions(name, folderSeason)) {
            Optional<EpisodeDetails> first = episodes.episode(id, position.season(), position.episode());
            if (first.isPresent()) {
                List<EpisodeDetails> found = new ArrayList<>(List.of(first.get()));
                EpisodeTags.secondEpisode(name)
                        .flatMap(second -> episodes.episode(id, position.season(), second))
                        .ifPresent(found::add);
                return Optional.of(new EpisodeLookup(Optional.of(position), found, titles));
            }
        }
        // A number no season holds may count from the series' first episode.
        for (int number : EpisodeReading.runningNumbers(name)) {
            Optional<EpisodeDetails> counted = episodes.counted(id, number);
            if (counted.isPresent()) {
                return Optional.of(new EpisodeLookup(
                        Optional.of(new EpisodeOrder.Position(counted.get().season(), counted.get().episode())),
                        List.of(counted.get()), titles));
            }
        }
        return Optional.empty();
    }

    /** The judge for stretches of a series that do not pair off: the language model, where one is set up. */
    private EpisodeAlignment.Judge judge() {
        ScraperSettings services = settings.services();
        if (!services.ollamaConfigured()) {
            return EpisodeAlignment.Judge.NONE;
        }
        return SeriesAlignment.askingModel(new OllamaTitleService(
                services.ollamaEndpoint(), services.ollamaApiKey(), services.ollamaModel(), usage));
    }

    /** Offers a folder of a root to be identified, if the root says what its folders hold. */
    void offer(MediaRootType rootType, Path folder) {
        if (!settings.ready()) {
            return;
        }
        switch (rootType) {
            case TV -> service.scrapeSeriesIfNeeded(folder);
            case MOVIES -> service.scrapeMovieIfNeeded(folder);
            case GENERAL, PHOTOS, MUSIC -> { }
        }
    }

    /** What was learned about a folder, if anything. */
    Optional<ScrapedMetadata> folder(MediaRootType rootType, Path folder) {
        return switch (rootType) {
            // A TV shelf's folder may hold a film rather than a series.
            case TV -> service.seriesStore().load(folder).or(() -> service.movieStore().load(folder));
            case MOVIES -> service.movieStore().load(folder);
            case GENERAL, PHOTOS, MUSIC -> Optional.empty();
        };
    }

    /** What was learned about one film sharing its folder with others, if anything. */
    Optional<ScrapedMetadata> video(MediaRootType rootType, Path videoFile) {
        return rootType == MediaRootType.MOVIES || rootType == MediaRootType.TV
                ? service.movieStore().loadForVideo(videoFile) : Optional.empty();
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
        Shutdown.now(executor);
    }
}

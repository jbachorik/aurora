package mediacenter.scrape;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.config.ScraperSettings;
import mediacenter.media.VideoFiles;

/**
 * Queues folder scrapes behind browsing, one at a time.
 *
 * <p>Browsing a TV or Movies shelf offers every folder on it to this service
 * — as a series or as a film, by the root's declaration — and the service
 * decides which are worth a scrape. A Movies shelf is also offered whole, so
 * {@link LooseMovieOrganizer} can give bare files folders of their own before
 * the scrapes reach them. Cheap disqualifications first — scraping switched
 * off, folder already tried since startup — and only then the real work,
 * serialised so twenty new titles never open twenty conversations with
 * TheTVDB at once.
 *
 * <p>"Already tried" is remembered per run and not on disk: a series or film
 * folder that found no confident match is left alone until the next start
 * rather than being retried on every visit, but is never marked failed
 * forever — the year a rename adds may arrive next week. A series folder
 * that <em>did</em> earn a match is a different question every time it comes
 * back on screen, not a settled one: it is asked again, cheaply — one
 * directory listing, no network — whether the season shape on disk still
 * matches what was on record, and only a real change opens a new
 * conversation with the provider. A film's identity does not grow a second
 * season, so a folder holding exactly one already-identified film stays
 * settled for good; a folder sharing itself between several films instead
 * asks {@link MovieScraper} on every visit whether any of them are still
 * waiting to be told apart.
 */
public final class ScrapeService {

    private static final Logger LOG = Logger.getLogger(ScrapeService.class.getName());

    /** Which pipeline a folder goes down; the root it sits under decides. */
    private enum Kind { SERIES, MOVIE }

    private final Supplier<ScraperSettings> settings;
    private final Executor backgroundExecutor;
    private final Executor notificationExecutor;
    private final MediaDurationProbe durationProbe;
    private final BiConsumer<Path, Path> onFileMoved;
    private final ScrapedMetadataStore seriesStore;
    private final ScrapedMetadataStore movieStore;
    private final PosterDownloader posters;
    private final Supplier<Optional<MatchReferee>> referee;
    private final Supplier<Optional<AnimationCheck>> animation;
    private final ModelUsage usage;
    private final LooseMovieOrganizer organizer = new LooseMovieOrganizer();

    /** One scrape at a time; the queue is the executor's. */
    private final Semaphore oneAtATime = new Semaphore(1);

    private final Set<Path> attempted = ConcurrentHashMap.newKeySet();

    /** Identified series folders whose shape was looked at this run. */
    private final Set<Path> shapeChecked = ConcurrentHashMap.newKeySet();

    /** Whether a folder on a TV shelf that holds films rather than a series has them identified as films. */
    private volatile boolean filmsOnSeriesShelves;

    /** Shelves already tidied this run; a tidy that moved nothing needs no second look. */
    private final Set<Path> organized = ConcurrentHashMap.newKeySet();

    /**
     * Who to tell when a subject gains metadata — a folder ordinarily, or one
     * film's own video when its folder shares itself with others; the browse
     * page showing it, mostly.
     */
    private volatile BiConsumer<Path, ScrapedMetadata> onScraped = (folder, metadata) -> { };

    /** Who to tell when a shelf's loose films were foldered; that page must reload. */
    private volatile Consumer<Path> onReorganized = folder -> { };

    /**
     * @param settings             read per scrape, so Settings changes apply to
     *                             the very next folder without a restart
     * @param backgroundExecutor   where the blocking work runs
     * @param notificationExecutor where {@link #setOnScraped} callbacks run —
     *                             the JavaFX thread, in the application
     * @param durationProbe        how a film's running time is read, when it
     *                             can be — libVLC in the application,
     *                             {@link MediaDurationProbe#none()} anywhere
     *                             a duration has no way of being known
     * @param onFileMoved          told about every relocated video, from and
     *                             to, so watched marks and playback history
     *                             can follow the file; called on the
     *                             background thread doing the moving
     */
    public ScrapeService(
            Supplier<ScraperSettings> settings,
            Executor backgroundExecutor,
            Executor notificationExecutor,
            MediaDurationProbe durationProbe,
            BiConsumer<Path, Path> onFileMoved) {
        this(settings, backgroundExecutor, notificationExecutor, durationProbe, onFileMoved,
                ScrapeLocations.besideMedia(), Optional::empty);
    }

    /**
     * @param locations where what is learned is kept
     * @param referee   the second opinion for a title the matcher would not
     *                  settle, looked up for each title so that a changed
     *                  setting counts at once
     */
    public ScrapeService(
            Supplier<ScraperSettings> settings,
            Executor backgroundExecutor,
            Executor notificationExecutor,
            MediaDurationProbe durationProbe,
            BiConsumer<Path, Path> onFileMoved,
            ScrapeLocations locations,
            Supplier<Optional<MatchReferee>> referee) {
        this(settings, backgroundExecutor, notificationExecutor, durationProbe, onFileMoved, locations, referee,
                Optional::empty);
    }

    /**
     * @param animation looks at a video when its title names both a cartoon
     *                  and a live-action film; looked up for each title, as
     *                  the referee is
     */
    public ScrapeService(
            Supplier<ScraperSettings> settings,
            Executor backgroundExecutor,
            Executor notificationExecutor,
            MediaDurationProbe durationProbe,
            BiConsumer<Path, Path> onFileMoved,
            ScrapeLocations locations,
            Supplier<Optional<MatchReferee>> referee,
            Supplier<Optional<AnimationCheck>> animation) {
        this(settings, backgroundExecutor, notificationExecutor, durationProbe, onFileMoved, locations, referee,
                animation, ModelUsage.none());
    }

    /** @param usage where the answers of the Ollama model that reads names are counted */
    public ScrapeService(
            Supplier<ScraperSettings> settings,
            Executor backgroundExecutor,
            Executor notificationExecutor,
            MediaDurationProbe durationProbe,
            BiConsumer<Path, Path> onFileMoved,
            ScrapeLocations locations,
            Supplier<Optional<MatchReferee>> referee,
            Supplier<Optional<AnimationCheck>> animation,
            ModelUsage usage) {
        this.usage = usage;
        this.settings = settings;
        this.backgroundExecutor = backgroundExecutor;
        this.notificationExecutor = notificationExecutor;
        this.durationProbe = durationProbe;
        this.onFileMoved = onFileMoved;
        this.seriesStore = ScrapedMetadataStore.series(locations);
        this.movieStore = ScrapedMetadataStore.movies(locations);
        this.posters = new PosterDownloader(locations);
        this.referee = referee;
        this.animation = animation;
    }

    /** Where series metadata is kept, for reading what was learned. */
    public ScrapedMetadataStore seriesStore() {
        return seriesStore;
    }

    /** Where movie metadata is kept, for reading what was learned. */
    public ScrapedMetadataStore movieStore() {
        return movieStore;
    }

    /** Registers the one interested party, replacing the previous one. */
    public void setOnScraped(BiConsumer<Path, ScrapedMetadata> listener) {
        this.onScraped = listener == null ? (folder, metadata) -> { } : listener;
    }

    /**
     * Has a folder on a TV shelf that is no series, but holds films — one
     * video, or videos that each carry a release year — identified as films,
     * kept in the movie store. Off unless asked for: the media center keeps
     * what it learns beside the media and shows no films on a TV shelf.
     */
    public void identifyFilmsOnSeriesShelves() {
        this.filmsOnSeriesShelves = true;
    }

    /** Registers who hears about a tidied shelf, replacing the previous one. */
    public void setOnReorganized(Consumer<Path> listener) {
        this.onReorganized = listener == null ? folder -> { } : listener;
    }

    /** Offers a folder from a TV shelf. Returns immediately. */
    public void scrapeSeriesIfNeeded(Path seriesFolder) {
        offer(seriesFolder, Kind.SERIES);
    }

    /** Offers a folder from a Movies shelf. Returns immediately. */
    public void scrapeMovieIfNeeded(Path movieFolder) {
        offer(movieFolder, Kind.MOVIE);
    }

    /**
     * Offers a Movies shelf whose loose files may want folders of their own.
     * Returns immediately; the tidy runs where the scrapes run, and every
     * folder it creates is queued for identification right after.
     */
    public void organizeLooseMovies(Path folder, boolean folderIsMediaRoot) {
        if (!settings.get().readyToScrape() || !organized.add(folder)) {
            return;
        }
        try {
            backgroundExecutor.execute(() -> organizeQuietly(folder, folderIsMediaRoot));
        } catch (RejectedExecutionException e) {
            // Shutdown; the shelf will be offered again next run.
        }
    }

    private void organizeQuietly(Path folder, boolean folderIsMediaRoot) {
        try {
            oneAtATime.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        List<LooseMovieOrganizer.Move> moves;
        try {
            if (!settings.get().readyToScrape()) {
                return;
            }
            moves = organizer.organize(folder, folderIsMediaRoot);
            for (LooseMovieOrganizer.Move move : moves) {
                onFileMoved.accept(move.from(), move.to());
            }
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Tidying " + folder + " failed");
            return;
        } finally {
            oneAtATime.release();
        }
        if (moves.isEmpty()) {
            return;
        }
        // Outside the semaphore on purpose: each offer only queues its own
        // background task, but taking the lock it will need while still
        // holding it reads like a deadlock waiting to be introduced.
        for (LooseMovieOrganizer.Move move : moves) {
            scrapeMovieIfNeeded(move.to().getParent());
        }
        Consumer<Path> listener = onReorganized;
        notificationExecutor.execute(() -> listener.accept(folder));
    }

    private void offer(Path folder, Kind kind) {
        Path folderName = folder.getFileName();
        if (folderName == null
                || SeriesEvidenceCollector.seasonNumberOf(folderName.toString()).isPresent()) {
            // A "Season 2" folder is part of a series, not a title of its own;
            // its parent is the folder whose name means something. The same
            // guard on a Movies shelf keeps a misfiled season from being
            // identified as a film called "Season 2".
            return;
        }
        Path parent = folder.getParent();
        if (parent != null && SeriesEvidenceCollector.seasonWithin(folderName.toString()).isPresent()
                && seriesStore.exists(parent)) {
            // "01 Ordinatory.(1.sezon)" inside the identified "Ordinatory" is its season.
            return;
        }
        if (!settings.get().readyToScrape()) {
            return;
        }
        // An identified series folder is worth a fresh look every time it is
        // offered — a season may have arrived since the last one — so only a
        // folder still waiting for its first match is rationed to one try per
        // run; asking a settled one again and again costs one stat, not a
        // conversation with anybody.
        boolean rationedByAttempt = !(kind == Kind.SERIES && seriesStore.exists(folder));
        if (rationedByAttempt && !attempted.add(folder)) {
            return;
        }
        try {
            backgroundExecutor.execute(() -> scrapeQuietly(folder, kind));
        } catch (RejectedExecutionException e) {
            // Shutdown; the folder will be offered again next run.
        }
    }

    private void scrapeQuietly(Path folder, Kind kind) {
        try {
            oneAtATime.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            ScraperSettings current = settings.get();
            // Looked at again behind the semaphore: the user may have switched
            // scraping off, or two visits may have queued this very folder
            // twice, while this one waited its turn.
            if (!current.readyToScrape()) {
                return;
            }
            if (kind == Kind.SERIES) {
                if (seriesStore.exists(folder) && heldWronglyAsSeries(folder)) {
                    SeriesScraper.forgetUnlessCorrected(seriesStore, folder);
                    return;
                }
                if (seriesStore.exists(folder) && !seriesNeedsAnotherLook(folder)) {
                    return;
                }
            } else if (movieStore.exists(folder)) {
                // A single-film folder fully identified has nothing left to
                // do; a folder shared between several films is MovieScraper's
                // own question, since it alone knows which of them are done.
                return;
            }
            List<Scraped> found = scrape(folder, kind, current);
            if (found.isEmpty() && kind == Kind.SERIES && filmsOnSeriesShelves && holdsFilms(folder)) {
                found = scrape(folder, Kind.MOVIE, current);
            }
            for (Scraped one : found) {
                BiConsumer<Path, ScrapedMetadata> listener = onScraped;
                notificationExecutor.execute(() -> listener.accept(one.subject(), one.metadata()));
            }
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, e, () -> "Scraping " + folder + " failed");
        } finally {
            oneAtATime.release();
        }
    }

    /**
     * Whether an already-identified series folder deserves the cost of asking
     * again: the season shape read off disk right now differs from what was
     * on record at the last successful scrape, and nobody has corrected the
     * file by hand since — a hand edit is left standing for good, the same
     * courtesy a folder the pipeline has never touched is shown.
     *
     * <p>A file predating this check, or one a stray write left unparsable,
     * carries no shape to compare against and is read the same way: nothing
     * confidently changed, so nothing is disturbed.
     */
    private boolean seriesNeedsAnotherLook(Path folder) {
        Optional<ScrapedMetadata> onRecord = seriesStore.load(folder);
        if (onRecord.isEmpty() || onRecord.get().diskEpisodeCount().isEmpty()) {
            return false;
        }
        if (seriesStore.handEditedSince(folder, onRecord.get())) {
            return false;
        }
        return new SeriesEvidenceCollector().collect(folder)
                .map(SeriesEvidence::totalEpisodes)
                .map(onDisk -> !onDisk.equals(onRecord.get().diskEpisodeCount().get()))
                .orElse(false);
    }

    /**
     * Whether a folder identified as a series is, looked at again, a
     * collection of other titles; an identification made before collections
     * were told apart may have named it after one of them. Asked once per
     * folder and run.
     */
    private boolean heldWronglyAsSeries(Path folder) {
        if (!shapeChecked.add(folder)) {
            return false;
        }
        return new SeriesEvidenceCollector().collect(folder)
                .filter(SeriesShape::inQuestion)
                .map(evidence -> SeriesShape.isCollection(evidence, referee.get()))
                .orElse(false);
    }

    /**
     * Whether a folder on a TV shelf holds films rather than a series: not one
     * film already identified, and either no series evidence and one video or
     * videos that each carry a release year, or numbered videos that are
     * shorts released one by one over the years, which the databases list as
     * films, not as a series.
     */
    private boolean holdsFilms(Path folder) {
        if (movieStore.exists(folder)) {
            return false;
        }
        return new SeriesEvidenceCollector().collect(folder).isPresent()
                ? holdsDatedShorts(folder)
                : holdsFilmNames(folder);
    }

    /** The names alone: one video, or every video carrying a release year. */
    static boolean holdsFilmNames(Path folder) {
        List<String> videos = videosIn(folder);
        return videos.size() == 1 || (!videos.isEmpty()
                && videos.stream().allMatch(name -> MovieEvidenceCollector.yearHintOf(name).isPresent()));
    }

    /**
     * Numbered videos that each carry their own release year, and not all the
     * same one: each a film of its own, though numbered like episodes. A
     * series' episodes are dated, if at all, by the season, not one by one.
     */
    static boolean holdsDatedShorts(Path folder) {
        List<String> videos = videosIn(folder);
        if (videos.size() < 2) {
            return false;
        }
        Set<Integer> years = new HashSet<>();
        for (String name : videos) {
            Optional<Integer> year = MovieEvidenceCollector.yearHintOf(name);
            if (year.isEmpty()) {
                return false;
            }
            years.add(year.get());
        }
        return years.size() > 1;
    }

    /** The folder's own videos, without samples and leftovers. */
    private static List<String> videosIn(Path folder) {
        List<String> videos = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (VideoFiles.isVideoFileName(name) && !VideoFiles.isJunk(name)
                        && !MovieEvidenceCollector.isSample(name) && Files.isRegularFile(entry)) {
                    videos.add(name);
                }
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        return videos;
    }

    /** One newly scraped subject — a folder, or one film's own video — paired with what was found. */
    private record Scraped(Path subject, ScrapedMetadata metadata) {
    }

    /**
     * Built fresh per scrape from the settings of the moment. A TheTVDB login
     * token is the only thing this discards, and one login per scraped title
     * is well within the API's manners.
     */
    private List<Scraped> scrape(Path folder, Kind kind, ScraperSettings current) {
        Optional<OllamaTitleService> ollama = current.ollamaConfigured()
                ? Optional.of(new OllamaTitleService(
                        current.ollamaEndpoint(), current.ollamaApiKey(), current.ollamaModel(), usage))
                : Optional.empty();
        MetadataProvider provider = buildProvider(current);
        Optional<MatchReferee> secondOpinion = referee.get();
        Optional<AnimationCheck> look = animation.get();
        return switch (kind) {
            case SERIES -> new SeriesScraper(
                    new SeriesEvidenceCollector(), ollama, provider, seriesStore, posters, secondOpinion, look)
                    .scrape(folder)
                    .map(metadata -> new Scraped(folder, metadata))
                    .map(List::of)
                    .orElse(List.of());
            case MOVIE -> new MovieScraper(
                    new MovieEvidenceCollector(durationProbe), ollama, provider, movieStore, posters, secondOpinion,
                    look)
                    .scrape(folder).stream()
                    .map(identified -> new Scraped(identified.subject(), identified.metadata()))
                    .toList();
        };
    }

    /**
     * Whichever database the user could get a key for; with both, TheTVDB —
     * the order {@link ScraperSettings#metadataProviderName()} promises, and
     * {@code readyToScrape} has already vouched that one key exists.
     */
    private static MetadataProvider buildProvider(ScraperSettings current) {
        return current.tvdbApiKey()
                .<MetadataProvider>map(TvdbClient::new)
                .orElseGet(() -> new TmdbClient(current.tmdbApiKey().orElseThrow()));
    }
}

package mediacenter.scrape;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.media.DisplayNames;
import mediacenter.media.VideoFiles;

/**
 * One movie folder, start to finish — {@link SeriesScraper}'s shorter sibling.
 *
 * <p>Same pipeline, one step lighter: there are no episodes to count, so the
 * cross-checks the provider's candidates face are the year and — where libVLC
 * could read the file — the running time against the official runtime, in
 * place of the season shape. What it loses in signals it makes up in
 * caution: the matcher's bar is higher, and a much-remade title with no year
 * anywhere is left unidentified on purpose.
 *
 * <p>Usually one film shares nothing with anyone: its evidence, its search,
 * its {@code aurora-movie.json}, all keyed by the folder alone. A folder
 * holding several films — a trilogy nobody split into subfolders — runs this
 * same pipeline once per video instead, each on the strength of its own file
 * name rather than the folder's, and each keeping its own metadata and poster
 * beside it rather than sharing the folder's.
 *
 * <p>Blocking throughout, like its sibling, and run from the same queue.
 */
public final class MovieScraper {

    private static final Logger LOG = Logger.getLogger(MovieScraper.class.getName());

    /**
     * How many search results are worth a runtime lookup — the same manners
     * as the series scraper's episode lookups, for the same reason.
     */
    private static final int CANDIDATES_TO_CHECK = 3;

    private final MovieEvidenceCollector evidenceCollector;
    private final Optional<OllamaTitleService> titleService;
    private final MetadataProvider provider;
    private final ScrapedMetadataStore store;
    private final PosterDownloader posters;
    private final Optional<MatchReferee> referee;
    private final Optional<AnimationCheck> animation;

    /**
     * One identified film, paired with exactly what it was identified for —
     * the folder, when it holds that one film alone, or that film's own video
     * when the folder shares itself with others.
     */
    public record Identified(Path subject, ScrapedMetadata metadata) {
    }

    public MovieScraper(
            MovieEvidenceCollector evidenceCollector,
            Optional<OllamaTitleService> titleService,
            MetadataProvider provider,
            ScrapedMetadataStore store,
            PosterDownloader posters) {
        this(evidenceCollector, titleService, provider, store, posters, Optional.empty());
    }

    /** @param referee asked when the matcher settles on no candidate */
    public MovieScraper(
            MovieEvidenceCollector evidenceCollector,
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
    public MovieScraper(
            MovieEvidenceCollector evidenceCollector,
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
     * Scrapes one folder — one film, ordinarily, several for a trilogy sharing
     * a folder — writing each film's {@code aurora-movie.json} and poster,
     * where it has none, on success.
     *
     * @return one entry per film newly identified; a film the folder already
     *         carried metadata for is left alone, and a candidate that earned
     *         no match is simply absent, ready to try again next time
     */
    public List<Identified> scrape(Path movieFolder) {
        List<MovieEvidence> found = evidenceCollector.collect(movieFolder);
        if (found.isEmpty()) {
            return List.of();
        }
        // A single film keys everything by the folder, exactly as it always
        // has; only a folder sharing itself between several films asks each
        // one to carry its own metadata and poster instead.
        // So does a collection: "Shrek" holding a folder per film and one loose
        // film beside them is named for the films, not for that one.
        boolean sharedFolder = found.size() > 1 || holdsFolders(movieFolder);

        List<Identified> identified = new ArrayList<>();
        for (MovieEvidence evidence : found) {
            Path videoFile = movieFolder.resolve(evidence.videoFileName());
            boolean already = sharedFolder ? store.existsForVideo(videoFile) : store.exists(movieFolder);
            if (already) {
                continue;
            }
            identifyOne(evidence, movieFolder, videoFile, sharedFolder).ifPresent(identified::add);
        }
        return List.copyOf(identified);
    }

    /**
     * What a film's own folder keeps beside the film: subtitles, extras, a
     * sample, artwork. None of them makes the folder a collection.
     */
    private static final Set<String> COMPANION_FOLDERS = Set.of(
            "other", "others", "subs", "subtitles", "extras", "extra", "featurettes", "bonus", "sample",
            "samples", "covers", "cover", "artwork", "art", "proof", "screens", "screenshots",
            "behind the scenes", "deleted scenes", "trailers", "trailer");

    /**
     * Whether a folder holds titles of its own: a subfolder with videos in it
     * that is not one of a film's companions.
     */
    private static boolean holdsFolders(Path folder) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder, Files::isDirectory)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (VideoFiles.isJunk(name) || name.startsWith(".") || name.startsWith("@") || name.startsWith("#")
                        || COMPANION_FOLDERS.contains(name.trim().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                if (holdsVideos(entry)) {
                    return true;
                }
            }
            return false;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static boolean holdsVideos(Path folder) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            for (Path entry : entries) {
                if (VideoFiles.isVideoFileName(entry.getFileName().toString()) || Files.isDirectory(entry)) {
                    return true;
                }
            }
            return false;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * The first of two titles a guess joins with a full stop ("Алиса в Стране
     * чудес. Алиса в Зазеркалье"), with the guess's year; empty when the
     * guess reads as one title. Each side must be a title of its own, so the
     * stop in "Mr. Deeds" or "Dr. No" does not split it.
     */
    static Optional<TitleGuess> firstOfTwo(TitleGuess guess) {
        int stop = guess.title().indexOf(". ");
        if (stop < 0) {
            return Optional.empty();
        }
        String first = guess.title().substring(0, stop).strip();
        String second = guess.title().substring(stop + 2).strip();
        boolean titles = first.split("\\s+").length >= 2 && second.split("\\s+").length >= 2;
        return titles ? Optional.of(new TitleGuess(first, guess.year())) : Optional.empty();
    }

    private Optional<Identified> identifyOne(
            MovieEvidence evidence, Path movieFolder, Path videoFile, boolean sharedFolder) {
        Optional<TitleGuess> guess = titleService.flatMap(service -> service.guessMovieTitle(evidence));
        guess.ifPresent(titleGuess -> LOG.log(Level.FINE, () -> "Ollama reads \"" + evidence.videoFileName()
                + "\" as \"" + titleGuess.title() + "\""));

        // A shared folder's own name is the trilogy's box title, not any one
        // film's — that film's own video name is the query that finds it.
        String fallbackQuery = sharedFolder
                ? DisplayNames.forFileName(evidence.videoFileName())
                : DisplayNames.forDirectory(movieFolder);
        // A file holding a film and its sequel is read by the models as both
        // titles at once, which no database lists: the first film is looked
        // for as well.
        Optional<TitleGuess> firstFilm = guess.flatMap(MovieScraper::firstOfTwo);
        List<TitleCandidate> searched = new ArrayList<>();
        guess.ifPresent(titleGuess -> searched.addAll(provider.searchMovies(titleGuess.title())));
        firstFilm.ifPresent(titleGuess -> provider.searchMovies(titleGuess.title()).stream()
                .filter(candidate -> searched.stream().noneMatch(known -> known.id() == candidate.id()))
                .forEach(searched::add));
        List<TitleCandidate> found = searched.isEmpty() ? provider.searchMovies(fallbackQuery) : searched;
        if (found.isEmpty()) {
            LOG.log(Level.INFO, () -> provider.name() + " has nothing for \"" + evidence.videoFileName() + "\"");
            return Optional.empty();
        }

        // Nor may the box title vouch for a film: "Shrek the Halls" in a folder
        // named "Shrek" is not Shrek, though the folder's name matches it
        // perfectly. In a shared folder each film is judged by its own name.
        MovieEvidence judged = sharedFolder
                ? new MovieEvidence(DisplayNames.forFileName(evidence.videoFileName()), evidence.videoFileName(),
                        evidence.yearHint(), evidence.duration())
                : evidence;
        // A cartoon and a live-action film of the same name: a look at the file
        // says which kind it is, and the other kind is out of the running.
        found = AnimationCheck.narrow(found,
                candidate -> MovieMatcher.titleScore(judged, guess, candidate) >= MovieMatcher.MINIMUM_TITLE_SCORE
                        || MovieMatcher.titleScore(judged, firstFilm, candidate) >= MovieMatcher.MINIMUM_TITLE_SCORE,
                () -> animation.flatMap(check -> check.isAnimated(videoFile)));

        // The runtime cross-check, where there is a file duration to check it
        // against; without one the per-film records would answer a question
        // nobody is asking, so they are not fetched at all.
        List<MovieMatcher.Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < found.size(); i++) {
            TitleCandidate candidate = found.get(i);
            candidates.add(new MovieMatcher.Candidate(
                    candidate,
                    evidence.duration().isPresent() && i < CANDIDATES_TO_CHECK
                            ? provider.movieRuntimeMinutes(candidate.id())
                            : Optional.empty()));
        }

        Optional<TitleCandidate> match = MovieMatcher.pick(judged, guess, candidates);
        if (match.isEmpty() && firstFilm.isPresent()) {
            match = MovieMatcher.pick(judged, firstFilm, candidates);
        }
        if (match.isEmpty() && referee.isPresent()) {
            // Nor may the decision model pick a film the name's year rules out.
            List<TitleCandidate> possible = found.stream()
                    .filter(candidate -> MovieMatcher.yearFits(evidence, candidate))
                    .toList();
            match = possible.isEmpty() ? Optional.empty()
                    : referee.get().choose("film", describe(evidence, guess), possible);
            match.ifPresent(chosen -> LOG.log(Level.INFO, () -> "The decision model settled \""
                    + evidence.videoFileName() + "\" as \"" + chosen.name() + "\""));
        }
        if (match.isEmpty()) {
            LOG.log(Level.INFO, () ->
                    "No " + provider.name() + " candidate earned \"" + evidence.videoFileName() + "\"");
            return Optional.empty();
        }

        TitleCandidate movie = match.get();
        ScrapedMetadata metadata = new ScrapedMetadata(
                provider.name(),
                movie.id(),
                movie.name(),
                movie.year(),
                movie.overview(),
                movie.status(),
                evidence.folderName(),
                Instant.now()).withOriginalTitle(movie.originalName());
        Path subject = sharedFolder ? videoFile : movieFolder;
        boolean saved = sharedFolder ? store.saveForVideo(videoFile, metadata) : store.save(movieFolder, metadata);
        if (!saved) {
            return Optional.empty();
        }
        movie.posterUrl().ifPresent(url -> {
            if (sharedFolder) {
                posters.downloadIfMissingForVideo(videoFile, url);
            } else {
                posters.downloadIfMissing(movieFolder, url);
            }
        });
        LOG.log(Level.INFO, () -> "Identified \"" + evidence.videoFileName() + "\" as \""
                + movie.name() + "\" (" + provider.name() + " movie " + movie.id() + ")");
        return Optional.of(new Identified(subject, metadata));
    }

    /** What the folder shows, for the referee. */
    static String describe(MovieEvidence evidence, Optional<TitleGuess> guess) {
        StringBuilder text = new StringBuilder("A video file named \"").append(evidence.videoFileName())
                .append("\" in a folder named \"").append(evidence.folderName()).append("\".");
        evidence.yearHint().ifPresent(year -> text.append(" Its name mentions the year ").append(year).append('.'));
        evidence.duration().ifPresent(duration ->
                text.append(" It runs ").append(duration.toMinutes()).append(" minutes."));
        guess.ifPresent(titleGuess -> text.append(" Read as the title \"").append(titleGuess.title()).append("\"."));
        return text.toString();
    }
}

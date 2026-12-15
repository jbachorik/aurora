package mediacenter.ingest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import mediacenter.media.VideoFiles;
import mediacenter.scrape.EpisodeTags;
import mediacenter.scrape.EpisodeTags.SeasonEpisode;
import mediacenter.scrape.MetadataProvider;
import mediacenter.scrape.MovieEvidence;
import mediacenter.scrape.MovieEvidenceCollector;
import mediacenter.scrape.MovieMatcher;
import mediacenter.scrape.SeriesEvidence;
import mediacenter.scrape.SeriesMatcher;
import mediacenter.scrape.TitleCandidate;
import mediacenter.scrape.TitleGuess;

/**
 * Works out what a downloaded file is, with the media center's own scraper
 * parts.
 *
 * <p>The same three steps the scraper takes for a folder, applied to one file:
 *
 * <ol>
 *   <li>the name says whether it is an episode — an {@code S01E02} tag — and
 *       gives a rough title: whatever stands in front of the tag, or the
 *       name with the release noise cleaned off;</li>
 *   <li>the language model, where one is configured, reads the name into a
 *       proper title;</li>
 *   <li>a metadata database, where a key is configured, confirms it — by the
 *       matchers' own conservative rules, so an unclear match confirms
 *       nothing.</li>
 * </ol>
 *
 * <p>Each step is optional and each failure falls back to the step before:
 * with neither a model nor a database the title is the cleaned file name.
 */
final class Identifier {

    /** The language model's part, behind an interface so tests need no network. */
    interface TitleReader {

        Optional<TitleGuess> seriesTitle(SeriesEvidence evidence);

        Optional<TitleGuess> movieTitle(MovieEvidence evidence);
    }

    /** Candidates looked up in detail; the rest are judged on the search result alone. */
    private static final int CANDIDATES_TO_CHECK = 3;

    /** Everything from the episode tag on, so that what is left is the series' name. */
    private static final Pattern FROM_EPISODE_TAG = Pattern.compile(
            "(?i)[\\s._\\-\\[(]*(?<![\\p{L}\\p{N}])(?:s\\d{1,2}[\\s._-]{0,3}ep?\\d{1,3}|\\d{1,2}x\\d{1,3})(?![\\p{L}\\p{N}]).*$");

    /** A trailing year and the release noise that follows it. */
    private static final Pattern FROM_YEAR = Pattern.compile("[\\s._\\-\\[({]+(?:19|20)\\d{2}(?![\\p{N}]).*$");

    /** What rippers append when there is no year to cut at. */
    private static final Pattern RELEASE_NOISE = Pattern.compile(
            "(?i)[\\s._\\-\\[(]+(?:2160p|1080p|720p|480p|x264|x265|h264|h265|hevc|xvid|divx|bluray|brrip|bdrip|"
                    + "dvdrip|hdrip|webrip|web-dl|webdl|hdtv|dual|ac3|aac|dts|proper|repack|extended|remastered|"
                    + "unrated|complete).*$");

    private final Optional<TitleReader> reader;
    private final Optional<MetadataProvider> provider;

    Identifier(Optional<TitleReader> reader, Optional<MetadataProvider> provider) {
        this.reader = reader;
        this.provider = provider;
    }

    /**
     * The quick reading of a name, without asking anyone: the kind, the rough
     * title and the episode. Enough to find a series that already has a folder.
     *
     * @param fileName   the video's file name
     * @param folderName the download's own folder when the file sits in one —
     *                   often the better-named of the two
     */
    static Identification fromName(String fileName, Optional<String> folderName) {
        String base = VideoFiles.withoutExtension(fileName);
        Optional<SeasonEpisode> episode = EpisodeTags.parse(base);
        if (episode.isPresent()) {
            String title = spaced(FROM_EPISODE_TAG.matcher(base).replaceFirst(""));
            if (title.isBlank()) {
                // "S01E02.mkv" inside "The.Lamplighters.S01.720p": the folder names the series.
                title = folderName.map(Identifier::roughSeriesTitle).orElse("");
            }
            if (!title.isBlank()) {
                return new Identification(Identification.Kind.SERIES, title, Optional.empty(), episode,
                        false, "file name");
            }
        }
        Optional<Integer> year = MovieEvidenceCollector.yearHintOf(base)
                .or(() -> folderName.flatMap(MovieEvidenceCollector::yearHintOf));
        return new Identification(Identification.Kind.MOVIE, roughMovieTitle(base), year, Optional.empty(),
                false, "file name");
    }

    /** The full identification: the name, then the model, then the database. */
    Identification identify(String fileName, Optional<String> folderName, Optional<Duration> duration) {
        Identification rough = fromName(fileName, folderName);
        return rough.kind() == Identification.Kind.SERIES
                ? identifySeries(rough, fileName, folderName)
                : identifyMovie(rough, fileName, folderName, duration);
    }

    private Identification identifySeries(Identification rough, String fileName, Optional<String> folderName) {
        SeasonEpisode tag = rough.episode().orElseThrow();
        TreeMap<Integer, Integer> shape = new TreeMap<>();
        // One file is one episode of its season; the matcher only objects to
        // a season on disk holding more than ever aired.
        shape.put(tag.season(), 1);
        SeriesEvidence evidence = new SeriesEvidence(folderName.orElse(rough.title()), shape, List.of(fileName));

        Optional<TitleGuess> guess = reader.flatMap(model -> model.seriesTitle(evidence));
        String title = guess.map(TitleGuess::title).orElse(rough.title());
        Optional<Integer> year = guess.flatMap(TitleGuess::year);
        String source = guess.isPresent() ? "language model" : rough.source();

        if (provider.isPresent()) {
            MetadataProvider database = provider.get();
            List<TitleCandidate> found = database.searchSeries(title);
            if (found.isEmpty() && guess.isPresent()) {
                found = database.searchSeries(rough.title());
            }
            List<SeriesMatcher.Candidate> candidates = new ArrayList<>();
            for (int i = 0; i < found.size(); i++) {
                TitleCandidate candidate = found.get(i);
                candidates.add(new SeriesMatcher.Candidate(candidate,
                        i < CANDIDATES_TO_CHECK ? database.episodesPerSeason(candidate.id()) : Optional.empty()));
            }
            // Judged against the rough title too: the evidence's folder name is
            // what the matcher compares when the model had nothing to say.
            SeriesEvidence judged = new SeriesEvidence(rough.title(), shape, List.of(fileName));
            Optional<TitleCandidate> match = SeriesMatcher.pick(judged, guess, candidates);
            if (match.isPresent()) {
                return new Identification(Identification.Kind.SERIES, match.get().name(),
                        match.get().year().or(() -> year), rough.episode(), true, database.name());
            }
        }
        return new Identification(Identification.Kind.SERIES, title, year, rough.episode(), false, source);
    }

    private Identification identifyMovie(
            Identification rough, String fileName, Optional<String> folderName, Optional<Duration> duration) {
        MovieEvidence evidence = new MovieEvidence(
                folderName.orElse(VideoFiles.withoutExtension(fileName)), fileName, rough.year(), duration);

        Optional<TitleGuess> guess = reader.flatMap(model -> model.movieTitle(evidence));
        String title = guess.map(TitleGuess::title).orElse(rough.title());
        Optional<Integer> year = guess.flatMap(TitleGuess::year).or(rough::year);
        String source = guess.isPresent() ? "language model" : rough.source();

        if (provider.isPresent()) {
            MetadataProvider database = provider.get();
            List<TitleCandidate> found = database.searchMovies(title);
            if (found.isEmpty() && guess.isPresent()) {
                found = database.searchMovies(rough.title());
            }
            List<MovieMatcher.Candidate> candidates = new ArrayList<>();
            for (int i = 0; i < found.size(); i++) {
                TitleCandidate candidate = found.get(i);
                candidates.add(new MovieMatcher.Candidate(candidate,
                        i < CANDIDATES_TO_CHECK && duration.isPresent()
                                ? database.movieRuntimeMinutes(candidate.id())
                                : Optional.empty()));
            }
            MovieEvidence judged = new MovieEvidence(rough.title(), fileName, year, duration);
            Optional<TitleCandidate> match = MovieMatcher.pick(judged, guess, candidates);
            if (match.isPresent()) {
                return new Identification(Identification.Kind.MOVIE, match.get().name(),
                        match.get().year().or(() -> year), Optional.empty(), true, database.name());
            }
        }
        return new Identification(Identification.Kind.MOVIE, title, year, Optional.empty(), false, source);
    }

    // -- reading names -------------------------------------------------------------

    private static String roughSeriesTitle(String folderName) {
        String cut = folderName.replaceFirst("(?i)[\\s._\\-\\[(]+(?:s\\d{1,2}|season[\\s._-]*\\d{1,2}|complete)\\b.*$", "");
        return spaced(RELEASE_NOISE.matcher(FROM_YEAR.matcher(cut).replaceFirst("")).replaceFirst(""));
    }

    private static String roughMovieTitle(String baseName) {
        String cut = FROM_YEAR.matcher(baseName).replaceFirst("");
        cut = RELEASE_NOISE.matcher(cut).replaceFirst("");
        String title = spaced(cut);
        // A name that was nothing but noise, or began with its year.
        return title.isBlank() ? spaced(baseName) : title;
    }

    /** Dots and underscores to spaces, runs of space to one. */
    private static String spaced(String text) {
        Matcher matcher = Pattern.compile("[._]+").matcher(text);
        return matcher.replaceAll(" ").replaceAll("\\s+", " ").replaceAll("[\\s\\-]+$", "").trim();
    }
}

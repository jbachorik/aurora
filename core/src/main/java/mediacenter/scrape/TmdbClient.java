package mediacenter.scrape;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;

/**
 * The little of TMDB's v3 API the scraper needs — the same four questions
 * {@link TvdbClient} answers, from the other big movie database.
 *
 * <p>Simpler transport than its sibling: there is no login and no token to
 * refresh. TMDB hands out two kinds of credential and both are accepted here
 * — the v4 "API Read Access Token" (a long dotted JWT, sent as a bearer) and
 * the short v3 "API Key" (sent as a query parameter); which one was pasted is
 * recognisable from its shape, so the user never has to say.
 *
 * <p>Simpler data, too: a series' record carries its seasons with their
 * episode counts outright — no paging through episodes — and a film's record
 * carries its runtime. What the search results lack is aliases; the original-
 * language title stands in as the one alias worth having, which is what lets
 * "La Casa de Papel" find Money Heist.
 *
 * <p>Failures are answered with empty results rather than exceptions, exactly
 * like the sibling: a scrape is a background nicety.
 */
public final class TmdbClient implements MetadataProvider {

    private static final Logger LOG = Logger.getLogger(TmdbClient.class.getName());

    public static final String DEFAULT_BASE_URL = "https://api.themoviedb.org/3";

    /**
     * Where poster paths resolve to. {@code w500} rather than the original:
     * a tile's poster column never shows more than that, and originals run
     * to several megabytes each over the share.
     */
    static final String IMAGE_BASE_URL = "https://image.tmdb.org/t/p/w500";

    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(30);

    private final String baseUrl;
    private final String apiKey;
    private final HttpClient client;
    private final Map<Long, Optional<String>> originalLanguages = new ConcurrentHashMap<>();

    public TmdbClient(String apiKey) {
        this(apiKey, DEFAULT_BASE_URL);
    }

    /** The base URL is a parameter so tests can point the client at themselves. */
    public TmdbClient(String apiKey, String baseUrl) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public String name() {
        return "TMDB";
    }

    @Override
    public List<TitleCandidate> searchSeries(String query) {
        return search("/search/tv", query, TmdbClient::parseSeriesSearch);
    }

    @Override
    public List<TitleCandidate> searchMovies(String query) {
        return search("/search/movie", query, TmdbClient::parseMovieSearch);
    }

    private List<TitleCandidate> search(
            String path, String query, Function<JsonObject, List<TitleCandidate>> parser) {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        return get(path + "?query=" + encoded + "&include_adult=false&page=1")
                .map(parser)
                .orElse(List.of());
    }

    @Override
    public Optional<Map<Integer, Integer>> episodesPerSeason(long seriesId) {
        return get("/tv/" + seriesId).flatMap(TmdbClient::parseEpisodesPerSeason);
    }

    @Override
    public Optional<Integer> movieRuntimeMinutes(long movieId) {
        return get("/movie/" + movieId).flatMap(TmdbClient::parseMovieRuntime);
    }

    /** One season's episodes, with their names and stories; empty when the season cannot be read. */
    public Optional<List<EpisodeDetails>> seasonEpisodes(long seriesId, int season) {
        return get("/tv/" + seriesId + "/season/" + season).map(document -> parseSeasonEpisodes(document, season));
    }

    /** One season's episodes in a language, as "ru". */
    public Optional<List<EpisodeDetails>> seasonEpisodes(long seriesId, int season, String language) {
        return get("/tv/" + seriesId + "/season/" + season + "?language="
                + URLEncoder.encode(language, StandardCharsets.UTF_8))
                .map(document -> parseSeasonEpisodes(document, season));
    }

    /**
     * One season's episodes, where TMDB has no English name for an episode
     * ("Episode 40") named as they are in the series' own language.
     */
    public Optional<List<EpisodeDetails>> namedSeasonEpisodes(long seriesId, int season) {
        Optional<List<EpisodeDetails>> english = seasonEpisodes(seriesId, season);
        if (english.isEmpty() || english.get().stream().noneMatch(details -> isPlaceholder(details.name()))) {
            return english;
        }
        Optional<String> language = originalLanguages.computeIfAbsent(seriesId,
                id -> get("/tv/" + id).flatMap(document -> document.nonBlankString("original_language")));
        if (language.isEmpty() || language.get().equals("en")) {
            return english;
        }
        return Optional.of(withOriginalNames(english.get(),
                seasonEpisodes(seriesId, season, language.get()).orElse(List.of())));
    }

    private static final Pattern PLACEHOLDER = Pattern.compile(
            "(?iu)(?:episode|épisode|episodio|folge|epizoda|epizóda|díl|серия|эпизод)\\s*\\d+");

    /** Whether a name is TMDB's stand-in for a missing one, as "Episode 40". */
    public static boolean isPlaceholder(String name) {
        return PLACEHOLDER.matcher(name.strip()).matches();
    }

    /** The English episodes, with each placeholder name and missing story taken from the original. */
    static List<EpisodeDetails> withOriginalNames(List<EpisodeDetails> english, List<EpisodeDetails> original) {
        Map<Integer, EpisodeDetails> byNumber = new HashMap<>();
        original.forEach(details -> byNumber.put(details.episode(), details));
        List<EpisodeDetails> named = new ArrayList<>();
        for (EpisodeDetails details : english) {
            EpisodeDetails own = byNumber.get(details.episode());
            if (own == null) {
                named.add(details);
                continue;
            }
            String name = isPlaceholder(details.name()) && !isPlaceholder(own.name()) ? own.name() : details.name();
            named.add(new EpisodeDetails(details.season(), details.episode(), name,
                    details.overview().or(own::overview),
                    details.runtimeMinutes() > 0 ? details.runtimeMinutes() : own.runtimeMinutes()));
        }
        return List.copyOf(named);
    }

    // -- response shapes -----------------------------------------------------

    /** Reads a TV search response. Static and pure so the shape stays testable offline. */
    public static List<TitleCandidate> parseSeriesSearch(JsonObject document) {
        return parseSearch(document, "name", "original_name", "first_air_date");
    }

    /** Reads a movie search response; the fields are named differently, nothing else is. */
    public static List<TitleCandidate> parseMovieSearch(JsonObject document) {
        return parseSearch(document, "title", "original_title", "release_date");
    }

    private static List<TitleCandidate> parseSearch(
            JsonObject document, String nameKey, String originalNameKey, String dateKey) {
        List<TitleCandidate> candidates = new ArrayList<>();
        for (JsonObject result : document.objectArray("results")) {
            Optional<Long> id = result.longValue("id");
            Optional<String> name = result.nonBlankString(nameKey);
            if (id.isEmpty() || name.isEmpty()) {
                continue;
            }
            // The original-language title is the only alias the search offers,
            // and only worth carrying when it actually differs.
            Optional<String> original = result.nonBlankString(originalNameKey)
                    .filter(text -> !text.equals(name.get()));
            List<String> aliases = original.map(List::of).orElse(List.of());
            candidates.add(new TitleCandidate(
                    id.get(),
                    name.get(),
                    aliases,
                    yearOf(result.nonBlankString(dateKey)),
                    result.nonBlankString("overview"),
                    // The search knows no status; the matcher never asks.
                    Optional.empty(),
                    result.nonBlankString("poster_path").map(path -> IMAGE_BASE_URL + path),
                    original,
                    animated(result)));
        }
        return List.copyOf(candidates);
    }

    /** The films TMDB recommends to those who liked a film; empty when it cannot be asked. */
    public Optional<List<Recommendation>> recommendedMovies(long movieId) {
        return get("/movie/" + movieId + "/recommendations?page=1").map(TmdbClient::parseMovieRecommendations);
    }

    /** The series TMDB recommends to those who liked a series; empty when it cannot be asked. */
    public Optional<List<Recommendation>> recommendedSeries(long seriesId) {
        return get("/tv/" + seriesId + "/recommendations?page=1").map(TmdbClient::parseSeriesRecommendations);
    }

    /** Reads a film's recommendations. Static and pure. */
    public static List<Recommendation> parseMovieRecommendations(JsonObject document) {
        return parseRecommendations(document, "title", "original_title", "release_date");
    }

    /** Reads a series' recommendations; the fields are named as in a series search. */
    public static List<Recommendation> parseSeriesRecommendations(JsonObject document) {
        return parseRecommendations(document, "name", "original_name", "first_air_date");
    }

    private static List<Recommendation> parseRecommendations(
            JsonObject document, String nameKey, String originalNameKey, String dateKey) {
        List<Recommendation> found = new ArrayList<>();
        for (JsonObject result : document.objectArray("results")) {
            Optional<Long> id = result.longValue("id");
            Optional<String> name = result.nonBlankString(nameKey);
            if (id.isEmpty() || name.isEmpty() || result.booleanValue("adult", false)) {
                continue;
            }
            double rating = result.get("vote_average")
                    .map(value -> value instanceof JsonNumber(double number) ? number : 0.0).orElse(0.0);
            found.add(new Recommendation(id.get(), name.get(), result.nonBlankString(originalNameKey),
                    yearOf(result.nonBlankString(dateKey)), result.nonBlankString("overview"),
                    result.nonBlankString("poster_path").map(path -> IMAGE_BASE_URL + path),
                    rating, result.longValue("vote_count").orElse(0L),
                    result.nonBlankString("original_language")));
        }
        return List.copyOf(found);
    }

    /**
     * Reads season sizes out of a series' record — carried whole, specials as
     * season zero, exactly the shape the cross-check wants.
     */
    public static Optional<Map<Integer, Integer>> parseEpisodesPerSeason(JsonObject document) {
        TreeMap<Integer, Integer> counts = new TreeMap<>();
        for (JsonObject season : document.objectArray("seasons")) {
            Optional<Long> number = season.longValue("season_number");
            Optional<Long> episodes = season.longValue("episode_count");
            if (number.isPresent() && episodes.isPresent() && episodes.get() > 0) {
                counts.merge(number.get().intValue(), episodes.get().intValue(), Integer::sum);
            }
        }
        return counts.isEmpty() ? Optional.empty() : Optional.of(counts);
    }

    /** TMDB's genre for animation, the same number for films and series. */
    static final long ANIMATION_GENRE = 16;

    /** Whether a search result is animated, as its genres say; empty when it names none. */
    static Optional<Boolean> animated(JsonObject result) {
        List<Long> genres = result.get("genre_ids")
                .filter(value -> value instanceof JsonArray)
                .map(value -> ((JsonArray) value).elements().stream()
                        .filter(item -> item instanceof JsonNumber)
                        .map(item -> (long) ((JsonNumber) item).value())
                        .toList())
                .orElse(List.of());
        return genres.isEmpty() ? Optional.empty() : Optional.of(genres.contains(ANIMATION_GENRE));
    }

    /** Reads a season's record: each episode with a number and a name. Static and pure. */
    public static List<EpisodeDetails> parseSeasonEpisodes(JsonObject document, int season) {
        List<EpisodeDetails> episodes = new ArrayList<>();
        for (JsonObject episode : document.objectArray("episodes")) {
            Optional<Long> number = episode.longValue("episode_number");
            Optional<String> name = episode.nonBlankString("name");
            if (number.isPresent() && name.isPresent()) {
                episodes.add(new EpisodeDetails(season, number.get().intValue(), name.get(),
                        episode.nonBlankString("overview"),
                        episode.longValue("runtime").map(Long::intValue).orElse(0)));
            }
        }
        return List.copyOf(episodes);
    }

    /** Reads the runtime out of a movie's record. Static and pure. */
    public static Optional<Integer> parseMovieRuntime(JsonObject document) {
        return document.longValue("runtime")
                .map(Long::intValue)
                .filter(minutes -> minutes > 0);
    }

    /** The date's leading year — TMDB writes {@code 2008-01-20}, or nothing at all. */
    static Optional<Integer> yearOf(Optional<String> date) {
        return date.filter(text -> text.length() >= 4)
                .map(text -> text.substring(0, 4))
                .filter(text -> text.chars().allMatch(Character::isDigit))
                .map(Integer::parseInt);
    }

    // -- transport ------------------------------------------------------------

    private Optional<JsonObject> get(String path) {
        try {
            // A v4 token is a dotted JWT and rides in the header; the short v3
            // key knows only the query string. The shape says which was pasted.
            boolean bearer = apiKey.contains(".");
            String separator = path.contains("?") ? "&" : "?";
            String uri = baseUrl + path
                    + (bearer ? "" : separator + "api_key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8));
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .uri(URI.create(uri))
                    .timeout(RESPONSE_TIMEOUT)
                    .header("Accept", "application/json")
                    .GET();
            if (bearer) {
                request.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> response = client.send(
                    request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                int status = response.statusCode();
                LOG.log(Level.INFO, () -> "TMDB answered HTTP " + status + " for " + path
                        + (status == 401 ? " — check the API key in Settings" : ""));
                return Optional.empty();
            }
            return Optional.of(Json.parseObject(response.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.INFO, e, () -> "TMDB request failed for " + path);
            return Optional.empty();
        }
    }
}

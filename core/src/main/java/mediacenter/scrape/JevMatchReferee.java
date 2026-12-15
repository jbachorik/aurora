package mediacenter.scrape;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * Asks a decision model (TypeSafe's Jev, through a {@code /api/v1/decisions}
 * endpoint) to pick the candidate a folder holds, as a single-choice question
 * with "none of these" among the options. A pick counts only when the model
 * gives it most of the probability; anything less is no match, and the
 * folder is tried again another time.
 */
public final class JevMatchReferee implements MatchReferee {

    private static final Logger LOG = Logger.getLogger(JevMatchReferee.class.getName());

    public static final String DEFAULT_ENDPOINT = "https://api.defapi.org";
    public static final String DEFAULT_MODEL = "typesafe/jev-1.14.0";

    /** How sure the model must be of one candidate before it is taken. */
    public static final double DEFAULT_THRESHOLD = 0.8;

    /** The candidates worth putting to it: past these the database's ranking has spoken. */
    static final int MAX_CANDIDATES = 5;

    private static final String NONE = "none";
    private static final String SHAPE = "shape";
    private static final String ONE_SERIES = "series";
    private static final String COLLECTION = "collection";
    private static final int OVERVIEW_CHARACTERS = 240;
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(30);

    private final String endpoint;
    private final String apiKey;
    private final String model;
    private final double threshold;
    private final ModelUsage usage;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public JevMatchReferee(String endpoint, String apiKey, String model, double threshold) {
        this(endpoint, apiKey, model, threshold, ModelUsage.none());
    }

    /** @param usage where each answer's tokens are counted */
    public JevMatchReferee(String endpoint, String apiKey, String model, double threshold, ModelUsage usage) {
        this.usage = usage;
        this.endpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.apiKey = apiKey;
        this.model = model;
        this.threshold = threshold;
    }

    @Override
    public Optional<TitleCandidate> choose(String kind, String evidence, List<TitleCandidate> candidates) {
        List<TitleCandidate> asked = candidates.stream().limit(MAX_CANDIDATES).toList();
        if (asked.isEmpty()) {
            return Optional.empty();
        }
        return ask(requestBody(kind, evidence, asked)).flatMap(answer -> pick(answer, asked, threshold));
    }

    @Override
    public Optional<Boolean> isOneSeries(String evidence) {
        return ask(shapeRequestBody(evidence)).flatMap(answer -> shape(answer, threshold));
    }

    /** Sends one question, returning the answer's body when the service gave one. */
    private Optional<String> ask(JsonObject body) {
        String sent = Json.write(body);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint + "/api/v1/decisions"))
                    .timeout(RESPONSE_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(sent, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                LOG.log(response.statusCode() == 401 || response.statusCode() == 403 ? Level.WARNING : Level.INFO,
                        () -> "The decision model answered HTTP " + response.statusCode()
                                + " — check its API key in Settings");
                return Optional.empty();
            }
            count(usage, model, sent, response.body());
            return Optional.of(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.INFO, e, () -> "The decision model could not be asked");
            return Optional.empty();
        }
    }

    /**
     * Counts an answer's tokens: as the service reports them where it does,
     * and otherwise guessed from the length of what went each way.
     */
    static void count(ModelUsage usage, String model, String sent, String received) {
        Optional<long[]> reported;
        try {
            reported = ModelUsage.usageTokens(Json.parseObject(received));
        } catch (JsonException | RuntimeException e) {
            reported = Optional.empty();
        }
        if (reported.isPresent()) {
            usage.used("Jev", model, reported.get()[0], reported.get()[1], false);
        } else {
            usage.used("Jev", model, ModelUsage.estimateTokens(sent), ModelUsage.estimateTokens(received), true);
        }
    }

    /** The request: what the folder shows, and one option per candidate plus "none". */
    JsonObject requestBody(String kind, String evidence, List<TitleCandidate> candidates) {
        Map<String, JsonValue> criteria = new LinkedHashMap<>();
        for (int i = 0; i < candidates.size(); i++) {
            criteria.put(key(i), new JsonString(describe(candidates.get(i))));
        }
        criteria.put(NONE, new JsonString("None of these is the " + kind + " the folder holds"));
        Map<String, JsonValue> question = new LinkedHashMap<>();
        question.put("type", new JsonString("choice"));
        question.put("instructions", new JsonString("Which " + kind
                + " are these files of? Choose \"none\" unless one candidate clearly matches the name, "
                + "the year and the shape of what is on disk."));
        question.put("criteria", new JsonObject(criteria));
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("model", new JsonString(model));
        body.put("state", new JsonString(evidence));
        body.put("questions", new JsonObject(Map.of("match", new JsonObject(question))));
        return new JsonObject(body);
    }

    /** The question whether a folder is one series or a collection of titles. */
    JsonObject shapeRequestBody(String evidence) {
        Map<String, JsonValue> criteria = new LinkedHashMap<>();
        criteria.put(ONE_SERIES, new JsonString(
                "One series: the folders inside are its seasons, parts, specials or extras"));
        criteria.put(COLLECTION, new JsonString(
                "A collection: the folders inside are different series or films, grouped together"));
        Map<String, JsonValue> question = new LinkedHashMap<>();
        question.put("type", new JsonString("choice"));
        question.put("instructions", new JsonString("Is this folder one series, or a collection of different "
                + "titles? A folder named after a genre, a studio, a person or a group of shows is a collection; "
                + "a folder whose folders are all the same show's seasons is one series."));
        question.put("criteria", new JsonObject(criteria));
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("model", new JsonString(model));
        body.put("state", new JsonString(evidence));
        body.put("questions", new JsonObject(Map.of(SHAPE, new JsonObject(question))));
        return new JsonObject(body);
    }

    /** True for one series, false for a collection, when the answer is sure enough of either. */
    static Optional<Boolean> shape(String responseBody, double threshold) {
        try {
            Optional<JsonObject> answer = object(Json.parseObject(responseBody), "answers")
                    .flatMap(answers -> object(answers, SHAPE));
            Optional<String> choice = answer.flatMap(found -> found.string("choice"))
                    .filter(found -> found.equals(ONE_SERIES) || found.equals(COLLECTION));
            if (choice.isEmpty() || probability(answer.get(), choice.get()) < threshold) {
                return Optional.empty();
            }
            return Optional.of(choice.get().equals(ONE_SERIES));
        } catch (JsonException e) {
            LOG.log(Level.INFO, () -> "The decision model's answer could not be read: " + e.getMessage());
            return Optional.empty();
        }
    }

    private static double probability(JsonObject answer, String choice) {
        return object(answer, "probabilities")
                .flatMap(probabilities -> probabilities.get(choice))
                .map(value -> value instanceof JsonNumber(double number) ? number : 0.0)
                .orElse(0.0);
    }

    /** The candidate the answer gives at least the threshold of probability, if any. */
    static Optional<TitleCandidate> pick(String responseBody, List<TitleCandidate> candidates, double threshold) {
        try {
            JsonObject response = Json.parseObject(responseBody);
            Optional<JsonObject> answer = object(response, "answers").flatMap(answers -> object(answers, "match"));
            Optional<String> choice = answer.flatMap(found -> found.string("choice"));
            if (choice.isEmpty() || choice.get().equals(NONE)) {
                return Optional.empty();
            }
            double probability = probability(answer.get(), choice.get());
            if (probability < threshold) {
                LOG.log(Level.FINE, () -> "The decision model leaned to " + choice.get()
                        + " at only " + probability);
                return Optional.empty();
            }
            for (int i = 0; i < candidates.size(); i++) {
                if (key(i).equals(choice.get())) {
                    return Optional.of(candidates.get(i));
                }
            }
            return Optional.empty();
        } catch (JsonException e) {
            LOG.log(Level.INFO, () -> "The decision model's answer could not be read: " + e.getMessage());
            return Optional.empty();
        }
    }

    private static Optional<JsonObject> object(JsonObject parent, String key) {
        return parent.get(key).filter(JsonObject.class::isInstance).map(JsonObject.class::cast);
    }

    private static String key(int index) {
        return "candidate" + (index + 1);
    }

    private static String describe(TitleCandidate candidate) {
        StringBuilder text = new StringBuilder(candidate.name());
        candidate.year().ifPresent(year -> text.append(" (").append(year).append(')'));
        if (!candidate.aliases().isEmpty()) {
            text.append(", also known as ").append(String.join(", ", candidate.aliases().stream().limit(4).toList()));
        }
        candidate.overview().ifPresent(overview -> text.append(": ").append(
                overview.length() > OVERVIEW_CHARACTERS ? overview.substring(0, OVERVIEW_CHARACTERS) + "…" : overview));
        return text.toString();
    }
}

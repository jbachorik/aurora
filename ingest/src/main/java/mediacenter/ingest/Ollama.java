package mediacenter.ingest;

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

import mediacenter.config.ScraperSettings;
import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.scrape.MovieEvidence;
import mediacenter.scrape.OllamaTitleService;
import mediacenter.scrape.SeriesEvidence;
import mediacenter.scrape.TitleGuess;

/**
 * The language model's two jobs in ingest: reading a title out of a release
 * name — the media center's own {@link OllamaTitleService}, used as it is —
 * and choosing a category for a title that has no folder yet.
 *
 * <p>Both are advisory. Every failure answers empty, and the caller falls back
 * to the cleaned file name and to the inbox.
 */
final class Ollama implements Identifier.TitleReader, CategoryAdvisor {

    private static final Logger LOG = Logger.getLogger(Ollama.class.getName());

    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(90);

    private final OllamaTitleService titles;
    private final String endpoint;
    private final Optional<String> apiKey;
    private final String model;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    Ollama(ScraperSettings settings) {
        this.endpoint = settings.ollamaEndpoint().replaceAll("/+$", "");
        this.apiKey = settings.ollamaApiKey();
        this.model = settings.ollamaModel();
        this.titles = new OllamaTitleService(settings.ollamaEndpoint(), settings.ollamaApiKey(), settings.ollamaModel());
    }

    @Override
    public Optional<TitleGuess> seriesTitle(SeriesEvidence evidence) {
        return titles.guessTitle(evidence);
    }

    @Override
    public Optional<TitleGuess> movieTitle(MovieEvidence evidence) {
        return titles.guessMovieTitle(evidence);
    }

    @Override
    public Optional<Advice> advise(Identification identification, String fileName, List<String> categories) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint + "/api/chat"))
                    .timeout(RESPONSE_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            Json.write(requestBody(buildPrompt(identification, fileName, categories))),
                            StandardCharsets.UTF_8));
            apiKey.ifPresent(key -> request.header("Authorization", "Bearer " + key));
            HttpResponse<String> response = client.send(
                    request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                LOG.log(Level.INFO, () -> "Ollama answered HTTP " + response.statusCode()
                        + " when asked where \"" + identification.title() + "\" belongs");
                return Optional.empty();
            }
            return parseAdvice(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            LOG.log(Level.INFO, e, () -> "Could not ask where \"" + identification.title() + "\" belongs");
            return Optional.empty();
        }
    }

    private JsonObject requestBody(String prompt) {
        Map<String, JsonValue> message = new LinkedHashMap<>();
        message.put("role", new JsonString("user"));
        message.put("content", new JsonString(prompt));
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("model", new JsonString(model));
        body.put("messages", new JsonArray(List.of(new JsonObject(message))));
        body.put("stream", new JsonBoolean(false));
        body.put("format", new JsonString("json"));
        body.put("options", new JsonObject(Map.of("temperature", new JsonNumber(0))));
        return new JsonObject(body);
    }

    /** The question, built from nothing but its arguments so tests can hold it still. */
    static String buildPrompt(Identification identification, String fileName, List<String> categories) {
        boolean series = identification.kind() == Identification.Kind.SERIES;
        StringBuilder prompt = new StringBuilder();
        prompt.append("A home video library is organised into folders. A new ")
                .append(series ? "television series" : "film")
                .append(" has to be filed into one of them.\n")
                .append("Title: ").append(identification.title());
        identification.year().ifPresent(year -> prompt.append(" (").append(year).append(')'));
        prompt.append("\nFile name: ").append(fileName).append('\n')
                .append("Existing folders:\n");
        for (String category : categories) {
            prompt.append("- ").append(category).append('\n');
        }
        prompt.append("Pick the existing folder that fits best. Only if none fits at all, propose a new ")
                .append("folder as a sibling of the existing ones, named in their style.\n")
                .append("Answer with JSON only, exactly {\"category\": string, \"confidence\": number} — ")
                .append("the folder exactly as listed (or the new one, with the same prefix), and your ")
                .append("confidence between 0 and 1 that this is where the owner would file it.");
        return prompt.toString();
    }

    /** Reads the advice out of the chat response; public shapes only, no guessing. */
    static Optional<Advice> parseAdvice(String responseBody) {
        try {
            JsonObject response = Json.parseObject(responseBody);
            Optional<String> content = response.get("message")
                    .flatMap(value -> value instanceof JsonObject message
                            ? message.nonBlankString("content")
                            : Optional.empty());
            if (content.isEmpty()) {
                return Optional.empty();
            }
            String text = content.get().trim();
            if (text.startsWith("```")) {
                text = text.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("\\s*```$", "");
            }
            JsonObject answer = Json.parseObject(text);
            Optional<String> category = answer.nonBlankString("category");
            Optional<Double> confidence = answer.get("confidence")
                    .flatMap(value -> value instanceof JsonNumber(double number)
                            ? Optional.of(number)
                            : Optional.<Double>empty());
            if (category.isEmpty() || confidence.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new Advice(category.get(), Math.max(0, Math.min(1, confidence.get()))));
        } catch (JsonException | RuntimeException e) {
            LOG.log(Level.FINE, "Unreadable category advice", e);
            return Optional.empty();
        }
    }
}

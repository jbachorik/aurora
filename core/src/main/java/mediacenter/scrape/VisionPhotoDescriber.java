package mediacenter.scrape;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * A line about a photograph, written by a vision model on Ollama from a small
 * copy of it, to show beside it on the television.
 */
public final class VisionPhotoDescriber {

    private static final Logger LOG = Logger.getLogger(VisionPhotoDescriber.class.getName());

    /** Longer than this, a line no longer reads at a glance across the room. */
    static final int MOST_CHARACTERS = 120;

    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(60);

    private static final String QUESTION = "Describe this photograph in one short line of at most twelve words, "
            + "as a caption in a family album: what is in it, plainly, without starting with \"A photo of\" "
            + "and without guessing names. Reply only with JSON {\"description\": \"...\"}.";

    private final String endpoint;
    private final Optional<String> apiKey;
    private final String model;
    private final ModelUsage usage;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /** @param usage where each answer's tokens are counted */
    public VisionPhotoDescriber(String endpoint, Optional<String> apiKey, String model, ModelUsage usage) {
        this.endpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.apiKey = apiKey;
        this.model = model;
        this.usage = usage;
    }

    /** A line about the photograph, given as a JPEG; empty when the model cannot be asked or says nothing. */
    public Optional<String> describe(byte[] jpeg) {
        Map<String, JsonValue> message = new LinkedHashMap<>();
        message.put("role", new JsonString("user"));
        message.put("content", new JsonString(QUESTION));
        message.put("images", new JsonArray(List.of(new JsonString(Base64.getEncoder().encodeToString(jpeg)))));
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("model", new JsonString(model));
        body.put("messages", new JsonArray(List.of(new JsonObject(message))));
        body.put("stream", new JsonBoolean(false));
        body.put("format", new JsonString("json"));
        body.put("options", new JsonObject(Map.of("temperature", new JsonNumber(0.2))));
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint + "/api/chat"))
                    .timeout(RESPONSE_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(new JsonObject(body)), StandardCharsets.UTF_8));
            apiKey.ifPresent(key -> request.header("Authorization", "Bearer " + key));
            HttpResponse<String> response = client.send(request.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                LOG.log(Level.INFO, () -> "The vision model answered HTTP " + response.statusCode());
                return Optional.empty();
            }
            OllamaTitleService.count(usage, model, response.body());
            return parse(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            LOG.log(Level.INFO, () -> "The vision model could not be asked about a photograph: " + e.getMessage());
            return Optional.empty();
        }
    }

    /** The model's line, tidied. Static and pure so the shape stays testable offline. */
    static Optional<String> parse(String responseBody) {
        try {
            Optional<String> content = Json.parseObject(responseBody).get("message")
                    .flatMap(value -> value instanceof JsonObject reply ? reply.nonBlankString("content")
                            : Optional.empty());
            if (content.isEmpty()) {
                return Optional.empty();
            }
            return Json.parseObject(OllamaTitleService.withoutCodeFence(content.get())).nonBlankString("description")
                    .map(VisionPhotoDescriber::tidy)
                    .filter(line -> !line.isEmpty());
        } catch (JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    static String tidy(String line) {
        String tidy = line.strip().replaceAll("\\s+", " ");
        if (tidy.endsWith(".") && !tidy.endsWith("..")) {
            tidy = tidy.substring(0, tidy.length() - 1);
        }
        if (tidy.length() > MOST_CHARACTERS) {
            int cut = tidy.lastIndexOf(' ', MOST_CHARACTERS - 1);
            tidy = tidy.substring(0, cut > 40 ? cut : MOST_CHARACTERS - 1) + "…";
        }
        return tidy.isEmpty() ? tidy : Character.toUpperCase(tidy.charAt(0)) + tidy.substring(1);
    }
}

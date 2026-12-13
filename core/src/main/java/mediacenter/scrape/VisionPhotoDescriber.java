package mediacenter.scrape;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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

    private static final String LABEL_QUESTION = "Look at this photograph from a family album and reply only with "
            + "JSON {\"description\": \"...\", \"tags\": [...], \"people\": 0}: the description one short line of at "
            + "most twelve words saying plainly what is in it, without starting with \"A photo of\" and without "
            + "guessing names; the tags up to twelve lower-case English words or short phrases for what can be seen "
            + "(things, animals, plants, scenery, weather, activities, the kind of place, the season, day or night); "
            + "people how many people can be seen, 0 if none.";

    /** Most tags kept for a photograph. */
    static final int MOST_TAGS = 16;

    /**
     * What a photograph shows, for finding it again.
     *
     * @param description a line about it, as {@link #describe} writes
     * @param tags        lower-case words or phrases for what can be seen
     * @param people      how many people can be seen
     */
    public record Label(String description, List<String> tags, int people) {
        public Label {
            tags = List.copyOf(tags);
        }
    }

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
        return ask(QUESTION, jpeg).flatMap(VisionPhotoDescriber::parse);
    }

    /** A line, tags and how many people, for the photograph given as a JPEG; empty when there is no answer. */
    public Optional<Label> label(byte[] jpeg) {
        return ask(LABEL_QUESTION, jpeg).flatMap(VisionPhotoDescriber::parseLabel);
    }

    /** The model's reply's body, counted; empty with the reason logged. */
    private Optional<String> ask(String question, byte[] jpeg) {
        Map<String, JsonValue> message = new LinkedHashMap<>();
        message.put("role", new JsonString("user"));
        message.put("content", new JsonString(question));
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
            return Optional.of(response.body());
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

    /** The model's label, tidied: a line, tags without repeats, and a count of people, none if not said. */
    static Optional<Label> parseLabel(String responseBody) {
        try {
            Optional<String> content = Json.parseObject(responseBody).get("message")
                    .flatMap(value -> value instanceof JsonObject reply ? reply.nonBlankString("content")
                            : Optional.empty());
            if (content.isEmpty()) {
                return Optional.empty();
            }
            JsonObject answer = Json.parseObject(OllamaTitleService.withoutCodeFence(content.get()));
            Optional<String> line = answer.nonBlankString("description").map(VisionPhotoDescriber::tidy)
                    .filter(text -> !text.isEmpty());
            if (line.isEmpty()) {
                return Optional.empty();
            }
            LinkedHashSet<String> tags = new java.util.LinkedHashSet<>();
            answer.get("tags").ifPresent(value -> {
                if (value instanceof JsonArray list) {
                    for (JsonValue item : list.elements()) {
                        if (item instanceof JsonString(String tag) && !tag.isBlank() && tags.size() < MOST_TAGS) {
                            tags.add(tag.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " "));
                        }
                    }
                }
            });
            int people = answer.get("people")
                    .map(value -> value instanceof JsonNumber(double count) ? (int) Math.max(0, Math.round(count)) : 0)
                    .orElse(0);
            return Optional.of(new Label(line.get(), List.copyOf(tags), people));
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

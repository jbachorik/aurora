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

    /** How the caption is to be written, the same whether it is asked for alone or with tags. */
    private static final String CAPTION = "a caption of at most fourteen words that the family would find telling: "
            + "where it is, from the place or from the folder names where they name a place, a trip or an occasion "
            + "(they may also be dates or mean nothing), together with what is particular in the picture, named "
            + "as specifically as you can see it: which landmark or what kind of building, the view, the "
            + "occasion, what the people are doing (\"a hilltop cross above the sea\", not \"a landmark\"). "
            + "Do not give the date or the year: it is shown beside the caption. Write it in English, do not start "
            + "with \"A photo of\", and do not guess people's names. If all you could say would fit countless "
            + "photographs (\"people smiling\", \"a room with furniture\", \"a person standing outside\"), make "
            + "the description empty instead";

    private static final String QUESTION = "This photograph is from a family album. Write " + CAPTION + ". "
            + "Reply only with JSON {\"description\": \"...\"}.";

    private static final String LABEL_QUESTION = "This photograph is from a family album. Reply only with "
            + "JSON {\"description\": \"...\", \"tags\": [...], \"people\": 0}: the description " + CAPTION
            + "; the tags up to twelve lower-case English words or short phrases for what can be seen "
            + "(things, animals, plants, scenery, weather, activities, the kind of place, the season, day or night); "
            + "people how many people can be seen, 0 if none.";

    /**
     * Whether a photograph stands the right way up. Asked alone the model
     * cannot say which way a turned one is turned, but it rarely calls an
     * upright one turned: only those it calls turned are looked at again.
     */
    private static final String TURN_QUESTION = "This photograph may have been stored turned on its side or upside "
            + "down. How many degrees clockwise must it be turned so that it stands the right way up (sky up, people "
            + "upright, text readable)? Reply only with JSON {\"turn\": N} where N is 0, 90, 180 or 270.";

    /** Which of four copies of a photograph, each turned differently, stands the right way up: this it sees. */
    private static final String UPRIGHT_QUESTION = "These are four copies of one photograph, each turned "
            + "differently, in a 2x2 grid numbered 1 (top left), 2 (top right), 3 (bottom left), 4 (bottom right). "
            + "Which one stands the right way up (sky up, people upright, text readable)? Reply only with JSON "
            + "{\"upright\": N} where N is 1, 2, 3 or 4.";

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

    /**
     * A line about the photograph, given as a JPEG: an empty line when the
     * model found nothing particular to say; empty when it cannot be asked.
     *
     * @param known what is known about it already, in a few lines: its
     *              folders, where and when it was taken; may be blank
     */
    public Optional<String> describe(byte[] jpeg, String known) {
        return ask(question(QUESTION, known), jpeg).flatMap(VisionPhotoDescriber::parse);
    }

    /** A line, tags and how many people, for the photograph given as a JPEG; empty when there is no answer. */
    public Optional<Label> label(byte[] jpeg, String known) {
        return ask(question(LABEL_QUESTION, known), jpeg).flatMap(VisionPhotoDescriber::parseLabel);
    }

    /** Whether the photograph, given as a JPEG, needs turning: 0 when upright; empty when there is no answer. */
    public Optional<Integer> turn(byte[] jpeg) {
        return ask(TURN_QUESTION, jpeg).flatMap(body -> number(body, "turn", List.of(0, 90, 180, 270)));
    }

    /**
     * Which copy stands the right way up in a 2x2 grid of four, given as a
     * JPEG: 1 top left to 4 bottom right; empty when there is no answer.
     */
    public Optional<Integer> upright(byte[] grid) {
        return ask(UPRIGHT_QUESTION, grid).flatMap(body -> number(body, "upright", List.of(1, 2, 3, 4)));
    }

    /** A whole number the model's JSON answer gives under the name, if it is one of those allowed. */
    static Optional<Integer> number(String responseBody, String name, List<Integer> allowed) {
        try {
            Optional<String> content = Json.parseObject(responseBody).get("message")
                    .flatMap(value -> value instanceof JsonObject reply ? reply.nonBlankString("content")
                            : Optional.empty());
            if (content.isEmpty()) {
                return Optional.empty();
            }
            return Json.parseObject(OllamaTitleService.withoutCodeFence(content.get())).get(name)
                    .flatMap(value -> value instanceof JsonNumber(double number) && number == Math.rint(number)
                            ? Optional.of((int) number) : Optional.empty())
                    .filter(allowed::contains);
        } catch (JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    static String question(String question, String known) {
        return known.isBlank() ? question : "What is known about it:\n" + known.strip() + "\n\n" + question;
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
        Reasoning.limit(body, model);
        body.put("format", new JsonString("json"));
        body.put("options", new JsonObject(Map.of("temperature", new JsonNumber(0.2))));
        try {
            HttpResponse<String> sent;
            do {
                HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(endpoint + "/api/chat"))
                        .timeout(RESPONSE_TIMEOUT)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(Json.write(new JsonObject(body)),
                                StandardCharsets.UTF_8));
                apiKey.ifPresent(key -> request.header("Authorization", "Bearer " + key));
                sent = client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (Reasoning.refused(model, sent.statusCode(), sent.body())) {
                    body.remove("think");
                    continue;
                }
                break;
            } while (true);
            HttpResponse<String> response = sent;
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
            return Json.parseObject(OllamaTitleService.withoutCodeFence(content.get())).string("description")
                    .map(VisionPhotoDescriber::tidy);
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
            // An empty line is an answer too: nothing particular to say about it.
            Optional<String> line = answer.string("description").map(VisionPhotoDescriber::tidy);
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

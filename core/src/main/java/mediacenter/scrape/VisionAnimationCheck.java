package mediacenter.scrape;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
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
 * Tells animation from live action by showing a few frames of the video to
 * a vision model on Ollama, and going with the majority.
 */
public final class VisionAnimationCheck implements AnimationCheck {

    private static final Logger LOG = Logger.getLogger(VisionAnimationCheck.class.getName());

    /** A small model that sees well enough for this, and answers in under a second. */
    public static final String DEFAULT_MODEL = "gemma4:31b";

    /** Three frames: one scene can mislead, three rarely all do. */
    static final int FRAMES = 3;

    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(30);

    private static final String QUESTION = "This is a still from a video. Is it animation (a cartoon, a CGI "
            + "animated film, stop-motion) or live action? Reply only with JSON {\"animated\": true} or "
            + "{\"animated\": false}.";

    /** Takes frames from a video, as JPEG pictures. */
    @FunctionalInterface
    public interface FrameSource {

        /** Up to {@code count} frames, spread across the video; none when it cannot be read. */
        List<byte[]> frames(Path video, int count);
    }

    private final String endpoint;
    private final Optional<String> apiKey;
    private final String model;
    private final FrameSource frames;
    private final ModelUsage usage;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public VisionAnimationCheck(String endpoint, Optional<String> apiKey, String model, FrameSource frames) {
        this(endpoint, apiKey, model, frames, ModelUsage.none());
    }

    /** @param usage where each answer's tokens are counted */
    public VisionAnimationCheck(String endpoint, Optional<String> apiKey, String model, FrameSource frames,
            ModelUsage usage) {
        this.usage = usage;
        this.endpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.apiKey = apiKey;
        this.model = model;
        this.frames = frames;
    }

    @Override
    public Optional<Boolean> isAnimated(Path video) {
        int animated = 0;
        int liveAction = 0;
        for (byte[] frame : frames.frames(video, FRAMES)) {
            Optional<Boolean> seen = ask(frame);
            if (seen.isPresent()) {
                if (seen.get()) {
                    animated++;
                } else {
                    liveAction++;
                }
            }
        }
        Optional<Boolean> verdict = animated == liveAction ? Optional.empty() : Optional.of(animated > liveAction);
        int forAnimated = animated;
        int forLiveAction = liveAction;
        LOG.log(Level.INFO, () -> "\"" + video.getFileName() + "\" looks "
                + verdict.map(yes -> yes ? "animated" : "live action").orElse("undecided")
                + " (" + forAnimated + " frames animated, " + forLiveAction + " live action)");
        return verdict;
    }

    private Optional<Boolean> ask(byte[] frame) {
        Map<String, JsonValue> message = new LinkedHashMap<>();
        message.put("role", new JsonString("user"));
        message.put("content", new JsonString(QUESTION));
        message.put("images", new JsonArray(List.of(new JsonString(Base64.getEncoder().encodeToString(frame)))));
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("model", new JsonString(model));
        body.put("messages", new JsonArray(List.of(new JsonObject(message))));
        body.put("stream", new JsonBoolean(false));
        Reasoning.limit(body, model);
        body.put("format", new JsonString("json"));
        body.put("options", new JsonObject(Map.of("temperature", new JsonNumber(0))));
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
            return parse(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (Exception e) {
            LOG.log(Level.INFO, () -> "The vision model could not be asked: " + e.getMessage());
            return Optional.empty();
        }
    }

    /** The model's answer about one frame. Static and pure so the shape stays testable offline. */
    static Optional<Boolean> parse(String responseBody) {
        try {
            Optional<String> content = Json.parseObject(responseBody).get("message")
                    .flatMap(value -> value instanceof JsonObject reply ? reply.nonBlankString("content")
                            : Optional.empty());
            if (content.isEmpty()) {
                return Optional.empty();
            }
            return Json.parseObject(OllamaTitleService.withoutCodeFence(content.get())).get("animated")
                    .flatMap(value -> value instanceof JsonBoolean answer ? Optional.of(answer.value())
                            : Optional.empty());
        } catch (JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }
}

package mediacenter.ingest;

import java.time.Duration;
import java.util.Locale;
import java.util.Optional;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * What ffprobe says a file holds: the codec of its first video and first audio
 * stream, its container, and how long it runs.
 *
 * @param videoCodec ffprobe's codec name — {@code h264}, {@code hevc},
 *                   {@code mpeg4} — or empty when there is no video stream
 * @param audioCodec the same for the first audio stream
 * @param container  ffprobe's format name, a comma-separated list such as
 *                   {@code mov,mp4,m4a,3gp,3g2,mj2}
 */
record MediaProbe(
        Optional<String> videoCodec, Optional<String> audioCodec, String container, Optional<Duration> duration) {

    boolean hasVideo() {
        return videoCodec.isPresent();
    }

    /** Whether the video can be carried into an MP4 untouched. */
    boolean videoIsTvCodec() {
        return videoCodec.map(codec -> codec.equals("h264") || codec.equals("hevc")).orElse(false);
    }

    /** Whether the audio can be carried untouched; a file without audio has nothing to convert. */
    boolean audioIsTvCodec() {
        return audioCodec.map(codec -> codec.equals("aac")).orElse(true);
    }

    boolean isMp4() {
        return container.contains("mp4");
    }

    /**
     * Reads the output of
     * {@code ffprobe -v error -print_format json -show_format -show_streams}.
     */
    static MediaProbe parse(String ffprobeJson) throws JsonException {
        JsonObject document = Json.parseObject(ffprobeJson);
        Optional<String> video = Optional.empty();
        Optional<String> audio = Optional.empty();
        Optional<Duration> duration = Optional.empty();
        for (JsonObject stream : document.objectArray("streams")) {
            String type = stream.string("codec_type").orElse("");
            Optional<String> codec = stream.nonBlankString("codec_name").map(name -> name.toLowerCase(Locale.ROOT));
            // A cover image is a video stream to ffprobe; it is not the film.
            boolean attachedPicture = stream.get("disposition")
                    .map(value -> value instanceof JsonObject disposition
                            && disposition.longValue("attached_pic").orElse(0L) == 1)
                    .orElse(false);
            if (type.equals("video") && video.isEmpty() && !attachedPicture) {
                video = codec;
                duration = seconds(stream, "duration");
            } else if (type.equals("audio") && audio.isEmpty()) {
                audio = codec;
            }
        }
        Optional<JsonObject> format = document.get("format")
                .flatMap(value -> value instanceof JsonObject object ? Optional.of(object) : Optional.empty());
        // The container's duration is the one a player shows; a stream's own
        // is the fallback for containers that do not state one.
        Optional<Duration> formatDuration = format.flatMap(object -> seconds(object, "duration"));
        String container = format.flatMap(object -> object.string("format_name")).orElse("");
        return new MediaProbe(video, audio, container, formatDuration.isPresent() ? formatDuration : duration);
    }

    /** ffprobe writes durations as strings, some builds as numbers. */
    private static Optional<Duration> seconds(JsonObject object, String key) {
        Optional<JsonValue> value = object.get(key);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        double seconds;
        if (value.get() instanceof JsonNumber(double number)) {
            seconds = number;
        } else if (value.get() instanceof JsonString(String text)) {
            try {
                seconds = Double.parseDouble(text.trim());
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        } else {
            return Optional.empty();
        }
        return seconds > 0 ? Optional.of(Duration.ofMillis(Math.round(seconds * 1000))) : Optional.empty();
    }
}

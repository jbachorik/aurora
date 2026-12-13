package mediacenter.convert;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * What ffprobe says a file holds: its video codec, every audio track, its
 * subtitle tracks, its container and how long it runs.
 *
 * @param videoCodec  ffprobe's codec name — {@code h264}, {@code hevc},
 *                    {@code mpeg4} — or empty when there is no video stream
 * @param audioCodecs the codec of each audio track, in stream order
 * @param subtitles   the subtitle tracks, in stream order
 * @param container   ffprobe's format name, a comma-separated list such as
 *                    {@code mov,mp4,m4a,3gp,3g2,mj2}
 */
public record MediaProbe(
        Optional<String> videoCodec,
        List<String> audioCodecs,
        List<Subtitle> subtitles,
        String container,
        Optional<Duration> duration) {

    /** Subtitle formats that are text and so can become WebVTT; the rest are pictures. */
    private static final Set<String> TEXT_SUBTITLES =
            Set.of("subrip", "srt", "ass", "ssa", "mov_text", "webvtt", "text", "microdvd", "subviewer");

    /**
     * One subtitle track.
     *
     * @param index    its position among the file's subtitle tracks, as
     *                 ffmpeg's {@code 0:s:N} counts them
     * @param language the language tag, when the file carries one
     */
    public record Subtitle(int index, String codec, Optional<String> language) {

        /** Whether it is text, which a television can be given as WebVTT; pictures cannot. */
        public boolean text() {
            return TEXT_SUBTITLES.contains(codec);
        }
    }

    public MediaProbe {
        audioCodecs = List.copyOf(audioCodecs);
        subtitles = List.copyOf(subtitles);
    }

    /** A file with at most one audio track and no subtitles — what most tests need. */
    public static MediaProbe of(
            Optional<String> videoCodec, Optional<String> audioCodec, String container, Optional<Duration> duration) {
        return new MediaProbe(videoCodec, audioCodec.stream().toList(), List.of(), container, duration);
    }

    public boolean hasVideo() {
        return videoCodec.isPresent();
    }

    /** The first audio track's codec. */
    public Optional<String> audioCodec() {
        return audioCodecs.stream().findFirst();
    }

    /** Whether the video can be carried into an MP4 untouched. */
    public boolean videoIsTvCodec() {
        return videoCodec.map(codec -> codec.equals("h264") || codec.equals("hevc")).orElse(false);
    }

    /** Whether every audio track can be carried untouched; a file without audio has nothing to convert. */
    public boolean audioIsTvCodec() {
        return audioCodecs.stream().allMatch(codec -> codec.equals("aac"));
    }

    public boolean isMp4() {
        return container.contains("mp4");
    }

    public List<Subtitle> textSubtitles() {
        return subtitles.stream().filter(Subtitle::text).toList();
    }

    /** Subtitles drawn as pictures (DVD, Blu-ray): an MP4 for a television cannot carry them. */
    public boolean hasPictureSubtitles() {
        return subtitles.stream().anyMatch(subtitle -> !subtitle.text());
    }

    /**
     * Reads the output of
     * {@code ffprobe -v error -print_format json -show_format -show_streams}.
     */
    public static MediaProbe parse(String ffprobeJson) throws JsonException {
        JsonObject document = Json.parseObject(ffprobeJson);
        Optional<String> video = Optional.empty();
        Optional<Duration> videoDuration = Optional.empty();
        List<String> audio = new ArrayList<>();
        List<Subtitle> subtitles = new ArrayList<>();
        for (JsonObject stream : document.objectArray("streams")) {
            String type = stream.string("codec_type").orElse("");
            String codec = stream.nonBlankString("codec_name").map(name -> name.toLowerCase(Locale.ROOT)).orElse("");
            // A cover image is a video stream to ffprobe; it is not the film.
            boolean attachedPicture = stream.get("disposition")
                    .map(value -> value instanceof JsonObject disposition
                            && disposition.longValue("attached_pic").orElse(0L) == 1)
                    .orElse(false);
            switch (type) {
                case "video" -> {
                    if (video.isEmpty() && !attachedPicture && !codec.isEmpty()) {
                        video = Optional.of(codec);
                        videoDuration = seconds(stream, "duration");
                    }
                }
                case "audio" -> audio.add(codec.isEmpty() ? "unknown" : codec);
                case "subtitle" -> subtitles.add(new Subtitle(subtitles.size(), codec, language(stream)));
                default -> {
                }
            }
        }
        Optional<JsonObject> format = document.get("format")
                .flatMap(value -> value instanceof JsonObject object ? Optional.of(object) : Optional.empty());
        // The container's duration is the one a player shows; a stream's own
        // is the fallback for containers that do not state one.
        Optional<Duration> formatDuration = format.flatMap(object -> seconds(object, "duration"));
        String container = format.flatMap(object -> object.string("format_name")).orElse("");
        return new MediaProbe(video, audio, subtitles, container,
                formatDuration.isPresent() ? formatDuration : videoDuration);
    }

    private static Optional<String> language(JsonObject stream) {
        return stream.get("tags")
                .flatMap(value -> value instanceof JsonObject tags ? tags.nonBlankString("language") : Optional.empty())
                .map(language -> language.toLowerCase(Locale.ROOT))
                .filter(language -> !language.equals("und"));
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

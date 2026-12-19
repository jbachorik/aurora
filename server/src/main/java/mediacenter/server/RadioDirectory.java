package mediacenter.server;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;

/**
 * Finding internet radio stations in radio-browser's free directory, by
 * their name or by what they play, the most listened to first. Only those
 * the pages can play are kept: an MP3 or AAC stream, working when the
 * directory last looked, and not HLS, which a browser plays only in parts.
 */
final class RadioDirectory {

    /** At most this many stations a search gives. */
    static final int MOST_FOUND = 40;

    private static final Set<String> PLAYABLE = Set.of("MP3", "AAC", "AAC+");

    private final Function<String, Optional<String>> fetch;

    /**
     * @param fetch reads a path of the directory's API, as "/json/stations/search?…",
     *              and gives its answer; empty where it could not
     */
    RadioDirectory(Function<String, Optional<String>> fetch) {
        this.fetch = fetch;
    }

    static RadioDirectory online(URI base) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        String root = base.toString().replaceAll("/+$", "");
        return new RadioDirectory(path -> {
            try {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(root + path))
                        .timeout(Duration.ofSeconds(15))
                        // radio-browser asks clients to say what they are.
                        .header("User-Agent", "Aurora media center")
                        .GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return response.statusCode() == 200 ? Optional.of(response.body()) : Optional.empty();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (IOException | RuntimeException e) {
                return Optional.empty();
            }
        });
    }

    /**
     * The stations whose name has the words, then those tagged with them.
     *
     * @return empty where the directory could not be asked; an empty list where it found none
     */
    Optional<List<RadioStation>> search(String words) {
        String asked = URLEncoder.encode(words.strip(), StandardCharsets.UTF_8);
        String common = "&hidebroken=true&order=clickcount&reverse=true&limit=" + (MOST_FOUND * 2);
        Optional<String> byName = fetch.apply("/json/stations/search?name=" + asked + common);
        Optional<String> byTag = fetch.apply("/json/stations/search?tag=" + asked + common);
        if (byName.isEmpty() && byTag.isEmpty()) {
            return Optional.empty();
        }
        Map<String, RadioStation> found = new LinkedHashMap<>();
        for (Optional<String> answer : List.of(byName, byTag)) {
            answer.ifPresent(text -> stations(text).forEach(station -> found.putIfAbsent(station.id(), station)));
        }
        return Optional.of(found.values().stream().limit(MOST_FOUND).toList());
    }

    /** The playable stations of one answer. */
    static List<RadioStation> stations(String answer) {
        List<RadioStation> stations = new ArrayList<>();
        JsonValue parsed;
        try {
            parsed = Json.parse(answer);
        } catch (JsonException e) {
            return stations;
        }
        if (!(parsed instanceof JsonArray array)) {
            return stations;
        }
        for (JsonValue item : array.elements()) {
            if (!(item instanceof JsonObject station)) {
                continue;
            }
            String codec = station.string("codec").orElse("").strip().toUpperCase(Locale.ROOT);
            boolean working = station.longValue("lastcheckok").orElse(1L) == 1L;
            boolean hls = station.longValue("hls").orElse(0L) == 1L;
            Optional<String> id = station.nonBlankString("stationuuid");
            Optional<String> name = station.nonBlankString("name").map(String::strip);
            Optional<String> url = station.nonBlankString("url_resolved").or(() -> station.nonBlankString("url"))
                    .filter(address -> address.startsWith("http://") || address.startsWith("https://"));
            if (!PLAYABLE.contains(codec) || !working || hls || id.isEmpty() || name.isEmpty() || url.isEmpty()) {
                continue;
            }
            stations.add(new RadioStation(id.get(), name.get(), url.get(), station.string("homepage").orElse(""),
                    station.string("favicon").orElse(""), station.string("country").orElse(""),
                    station.string("tags").orElse(""), codec,
                    station.get("bitrate").filter(JsonNumber.class::isInstance)
                            .map(value -> (int) ((JsonNumber) value).value()).orElse(0)));
        }
        return stations;
    }
}

package mediacenter.server;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

    /** A list with fewer stations than this takes in those of the broader genre too. */
    static final int FEW = 8;

    /** How long a ready-made list is kept before the directory is asked again. */
    static final Duration LIST_KEPT = Duration.ofDays(1);

    private record Listed(List<RadioStation> stations, Instant at) {
    }

    private final Function<String, Optional<String>> fetch;
    private final Clock clock;
    private final Map<String, Listed> lists = new ConcurrentHashMap<>();

    /**
     * @param fetch reads a path of the directory's API, as "/json/stations/search?…",
     *              and gives its answer; empty where it could not
     */
    RadioDirectory(Function<String, Optional<String>> fetch) {
        this(fetch, Clock.systemUTC());
    }

    RadioDirectory(Function<String, Optional<String>> fetch, Clock clock) {
        this.fetch = fetch;
        this.clock = clock;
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

    /** The stations listened to most. */
    Optional<List<RadioStation>> popular() {
        return list("/json/stations/search?" + LISTED);
    }

    /**
     * The stations most listened to of those tagged with the genre; where
     * that is only a few, those of the broader genre after them, "irish
     * folk" taking in "folk".
     */
    Optional<List<RadioStation>> genre(String genre) {
        String tag = genre.strip().toLowerCase(Locale.ROOT);
        Optional<List<RadioStation>> exact = list("/json/stations/search?tag=" + encoded(tag) + "&tagExact=true&" + LISTED);
        int space = Math.max(tag.lastIndexOf(' '), tag.lastIndexOf('-'));
        if (space < 0 || exact.map(List::size).orElse(0) >= FEW) {
            return exact;
        }
        Optional<List<RadioStation>> broader = genre(tag.substring(space + 1));
        if (exact.isEmpty() && broader.isEmpty()) {
            return Optional.empty();
        }
        Map<String, RadioStation> both = new LinkedHashMap<>();
        for (Optional<List<RadioStation>> part : List.of(exact, broader)) {
            part.ifPresent(stations -> stations.forEach(station -> both.putIfAbsent(station.id(), station)));
        }
        return Optional.of(both.values().stream().limit(MOST_FOUND).toList());
    }

    /**
     * The stations of several genres, taken in turn from each genre's list,
     * so that each has its share near the top.
     */
    Optional<List<RadioStation>> genres(List<String> genres) {
        List<List<RadioStation>> lists = genres.stream().map(this::genre).flatMap(Optional::stream).toList();
        if (lists.isEmpty()) {
            return Optional.empty();
        }
        Map<String, RadioStation> mixed = new LinkedHashMap<>();
        int longest = lists.stream().mapToInt(List::size).max().orElse(0);
        for (int i = 0; i < longest; i++) {
            for (List<RadioStation> list : lists) {
                if (i < list.size()) {
                    mixed.putIfAbsent(list.get(i).id(), list.get(i));
                }
            }
        }
        return Optional.of(mixed.values().stream().limit(MOST_FOUND).toList());
    }

    /** The stations most listened to of those speaking or singing in the language, named in English. */
    Optional<List<RadioStation>> language(String language) {
        return list("/json/stations/search?language=" + encoded(language.strip().toLowerCase(Locale.ROOT))
                + "&languageExact=true&" + LISTED);
    }

    private static final String LISTED = "hidebroken=true&order=clickcount&reverse=true&limit=" + (MOST_FOUND * 2);

    private static String encoded(String words) {
        return URLEncoder.encode(words, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A ready-made list, asked of the directory at most once a day; a failure is asked again next time. */
    private Optional<List<RadioStation>> list(String path) {
        Instant now = clock.instant();
        Listed known = lists.get(path);
        if (known != null && known.at().plus(LIST_KEPT).isAfter(now)) {
            return Optional.of(known.stations());
        }
        Optional<List<RadioStation>> asked = fetch.apply(path)
                .map(answer -> stations(answer).stream().limit(MOST_FOUND).toList());
        asked.ifPresent(stations -> lists.put(path, new Listed(stations, now)));
        // Where the directory does not answer, yesterday's list is better than none.
        return asked.or(() -> Optional.ofNullable(known).map(Listed::stations));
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

package mediacenter.server;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.server.MusicIdentity.Track;

/**
 * A track's lyrics, from LRCLIB (free, no key), timed line by line where it
 * has them, kept on the server's disk; a track it has none for is asked
 * about again only after a while.
 */
final class MusicLyrics {

    private static final Logger LOG = Logger.getLogger(MusicLyrics.class.getName());

    static final Duration MISS_KEPT = Duration.ofDays(30);

    /** A line sung from a moment on. */
    record Line(double seconds, String text) {
    }

    /**
     * What is known of a track's words.
     *
     * @param looking      whether they are still being looked up
     * @param synced       the lines with their moments, where known
     * @param plain        the words without moments
     * @param instrumental whether the track has none to sing
     */
    record Lyrics(boolean looking, List<Line> synced, Optional<String> plain, boolean instrumental) {

        static final Lyrics LOOKING = new Lyrics(true, List.of(), Optional.empty(), false);
        static final Lyrics NONE = new Lyrics(false, List.of(), Optional.empty(), false);
    }

    /** Finds a track's lyrics as LRCLIB gives them: its search's answer. */
    @FunctionalInterface
    interface Service {
        Optional<String> search(Track track);
    }

    private final Path folder;
    private final Service service;
    private final Clock clock;
    private final Set<String> looking = ConcurrentHashMap.newKeySet();

    MusicLyrics(Path folder, Service service, Clock clock) {
        this.folder = folder;
        this.service = service;
        this.clock = clock;
    }

    static MusicLyrics online(Path folder, URI base, Clock clock) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        String root = base.toString().replaceAll("/+$", "");
        return new MusicLyrics(folder, track -> {
            String query = "/api/search?track_name=" + encode(track.title()) + "&artist_name=" + encode(track.artist());
            try {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(root + query))
                        .timeout(Duration.ofSeconds(20))
                        // LRCLIB asks clients to say what they are.
                        .header("User-Agent", "Aurora media center")
                        .GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return response.statusCode() == 200 ? Optional.of(response.body()) : Optional.empty();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (IOException | RuntimeException e) {
                return Optional.empty();
            }
        }, clock);
    }

    /**
     * The track's lyrics as kept, or, the first time, looked up in the
     * background while the page asks again.
     *
     * @param key      what tells the track apart: its path, size and time
     * @param track    who and what it is, worked out only when looked up
     * @param duration its length in seconds as the player knows it; 0 if not
     */
    Lyrics lyrics(String key, Supplier<Optional<Track>> track, double duration) {
        Path file = folder.resolve(MusicCovers.name(key) + ".json");
        if (looking.contains(key)) {
            return Lyrics.LOOKING;
        }
        Optional<JsonObject> kept = read(file);
        if (kept.isPresent()) {
            boolean found = kept.get().get("found").map(value -> value instanceof JsonBoolean(boolean yes) && yes)
                    .orElse(false);
            long at = kept.get().get("at").map(value -> value instanceof JsonNumber(double millis) ? (long) millis : 0L)
                    .orElse(0L);
            if (found || clock.millis() - at < MISS_KEPT.toMillis()) {
                return of(kept.get());
            }
        }
        if (looking.add(key)) {
            Thread.ofVirtual().name("lyrics").start(() -> {
                try {
                    look(track, duration, file);
                } finally {
                    looking.remove(key);
                }
            });
        }
        return Lyrics.LOOKING;
    }

    private void look(Supplier<Optional<Track>> track, double duration, Path file) {
        Optional<Track> known = track.get();
        Optional<JsonObject> best = known.flatMap(service::search).flatMap(body -> best(body, known.get(), duration));
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("found", new JsonBoolean(best.isPresent()));
        members.put("at", new JsonNumber(clock.millis()));
        best.ifPresent(answer -> {
            answer.nonBlankString("syncedLyrics").ifPresent(lyrics -> members.put("synced", new JsonString(lyrics)));
            answer.nonBlankString("plainLyrics").ifPresent(lyrics -> members.put("plain", new JsonString(lyrics)));
            answer.get("instrumental").filter(value -> value instanceof JsonBoolean(boolean yes) && yes)
                    .ifPresent(value -> members.put("instrumental", new JsonBoolean(true)));
        });
        try {
            Files.createDirectories(folder);
            Path partial = file.resolveSibling(file.getFileName() + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep lyrics in " + file + ": " + e.getMessage());
        }
    }

    /**
     * The answer that is this track: by its artist, with words, timed ones
     * first, then the length nearest the track's, then on its album.
     */
    static Optional<JsonObject> best(String body, Track track, double duration) {
        try {
            JsonValue parsed = Json.parse(body);
            if (!(parsed instanceof JsonArray answers)) {
                return Optional.empty();
            }
            List<JsonObject> candidates = new ArrayList<>();
            for (JsonValue value : answers.elements()) {
                if (value instanceof JsonObject answer
                        && answer.nonBlankString("artistName").filter(name -> MusicIdentity.same(name, track.artist())).isPresent()
                        && answer.nonBlankString("trackName").filter(name -> MusicIdentity.same(name, track.title())).isPresent()
                        && (answer.nonBlankString("plainLyrics").isPresent()
                            || answer.get("instrumental").filter(v -> v instanceof JsonBoolean(boolean yes) && yes).isPresent())) {
                    double length = answer.get("duration").map(v -> v instanceof JsonNumber(double d) ? d : 0.0).orElse(0.0);
                    // A different recording runs a different length: a live one, an edit.
                    if (duration > 0 && length > 0 && Math.abs(length - duration) > 10) {
                        continue;
                    }
                    candidates.add(answer);
                }
            }
            return candidates.stream().max(Comparator
                    .comparing((JsonObject answer) -> answer.nonBlankString("syncedLyrics").isPresent())
                    .thenComparing(answer -> -Math.abs(answer.get("duration")
                            .map(v -> v instanceof JsonNumber(double d) ? d : 0.0).orElse(0.0) - duration))
                    .thenComparing(answer -> track.album().flatMap(album -> answer.nonBlankString("albumName")
                            .filter(name -> MusicIdentity.same(name, album))).isPresent()));
        } catch (JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Lyrics of(JsonObject kept) {
        boolean instrumental = kept.get("instrumental").filter(v -> v instanceof JsonBoolean(boolean yes) && yes).isPresent();
        List<Line> synced = kept.nonBlankString("synced").map(MusicLyrics::lines).orElse(List.of());
        return new Lyrics(false, synced, kept.nonBlankString("plain"), instrumental);
    }

    private static final Pattern STAMP = Pattern.compile("\\[(\\d{1,3}):(\\d{2}(?:[.:]\\d{1,3})?)]");

    /** "[01:02.50] words" lines, a line with several moments sung at each. */
    static List<Line> lines(String lrc) {
        List<Line> lines = new ArrayList<>();
        for (String raw : lrc.split("\\R")) {
            Matcher stamp = STAMP.matcher(raw);
            List<Double> moments = new ArrayList<>();
            int end = 0;
            while (stamp.find() && stamp.start() == end) {
                moments.add(Integer.parseInt(stamp.group(1)) * 60 + Double.parseDouble(stamp.group(2).replace(':', '.')));
                end = stamp.end();
            }
            String text = raw.substring(end).strip();
            for (double moment : moments) {
                lines.add(new Line(moment, text));
            }
        }
        lines.sort(Comparator.comparingDouble(Line::seconds));
        return List.copyOf(lines);
    }

    private static Optional<JsonObject> read(Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)));
        } catch (IOException | JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}

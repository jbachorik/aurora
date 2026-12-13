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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;

/**
 * Covers for music folders that have no picture: an album's cover, or an
 * artist's picture for an artist's folder, from a music catalogue's search
 * (Deezer's, which needs no key), kept on the server's disk. A folder nothing
 * was found for is asked about again only after a while.
 */
final class MusicCovers {

    private static final Logger LOG = Logger.getLogger(MusicCovers.class.getName());

    /** How long a folder nothing was found for waits before it is looked up again. */
    static final Duration MISS_KEPT = Duration.ofDays(30);

    static final int AT_ONCE = 2;

    /** What to look up. */
    sealed interface Query permits AlbumQuery, ArtistQuery {
    }

    record AlbumQuery(String artist, String album) implements Query {
    }

    record ArtistQuery(String artist) implements Query {
    }

    /** Finds the picture's address for a query, or none. */
    @FunctionalInterface
    interface Catalogue {
        Optional<URI> find(Query query);
    }

    /** Fetches a picture's bytes. */
    @FunctionalInterface
    interface Fetcher {
        Optional<byte[]> fetch(URI picture);
    }

    private final Path folder;
    private final Catalogue catalogue;
    private final Fetcher fetcher;
    private final Clock clock;
    private final Map<String, Long> misses = new ConcurrentHashMap<>();
    private final Set<String> looking = ConcurrentHashMap.newKeySet();
    private final Semaphore atOnce = new Semaphore(AT_ONCE);

    MusicCovers(Path folder, Catalogue catalogue, Fetcher fetcher, Clock clock) {
        this.folder = folder;
        this.catalogue = catalogue;
        this.fetcher = fetcher;
        this.clock = clock;
        readMisses();
    }

    /** Deezer's search, and fetching over HTTP. */
    static MusicCovers online(Path folder, URI api, Clock clock) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        return new MusicCovers(folder, query -> deezer(client, api, query), picture -> fetch(client, picture), clock);
    }

    /**
     * The cover kept for a folder; if there is none yet, it is looked up in the
     * background and the folder asked about again later finds it.
     *
     * @param key   what tells the folder apart: its place in the library
     * @param query what to look up, worked out only when it is
     */
    Optional<Path> cover(String key, Supplier<Optional<Query>> query) {
        Path file = folder.resolve(name(key) + ".jpg");
        if (Files.isRegularFile(file)) {
            return Optional.of(file);
        }
        Long missed = misses.get(key);
        if (missed != null && clock.millis() - missed < MISS_KEPT.toMillis()) {
            return Optional.empty();
        }
        if (looking.add(key)) {
            Thread.ofVirtual().name("cover").start(() -> look(key, query, file));
        }
        return Optional.empty();
    }

    /** Whether a lookup for the folder is under way, for tests and the page's asking again. */
    boolean looking(String key) {
        return looking.contains(key);
    }

    private void look(String key, Supplier<Optional<Query>> query, Path file) {
        atOnce.acquireUninterruptibly();
        try {
            Optional<byte[]> picture = query.get().flatMap(catalogue::find).flatMap(fetcher::fetch);
            if (picture.isPresent()) {
                Files.createDirectories(folder);
                Path partial = file.resolveSibling(file.getFileName() + ".partial");
                Files.write(partial, picture.get());
                Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
            } else {
                misses.put(key, clock.millis());
                saveMisses();
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not look up a cover for " + key + ": " + e.getMessage());
            misses.put(key, clock.millis());
        } finally {
            atOnce.release();
            looking.remove(key);
        }
    }

    static String name(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 24);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // -- the catalogue -----------------------------------------------------------------

    private static Optional<URI> deezer(HttpClient client, URI api, Query query) {
        String base = api.toString().replaceAll("/+$", "");
        String path = switch (query) {
            case AlbumQuery album -> "/search/album?q=" + encode("artist:\"" + album.artist() + "\" album:\"" + album.album() + "\"");
            case ArtistQuery artist -> "/search/artist?q=" + encode(artist.artist());
        };
        try {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofSeconds(20)).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            return chosen(query, response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** The first result whose artist, and album, are the ones asked for; the catalogue's guesses are not trusted. */
    static Optional<URI> chosen(Query query, String body) {
        try {
            Optional<JsonValue> data = Json.parseObject(body).get("data");
            if (data.isEmpty() || !(data.get() instanceof JsonArray results)) {
                return Optional.empty();
            }
            for (JsonValue value : results.elements()) {
                if (!(value instanceof JsonObject result)) {
                    continue;
                }
                Optional<String> picture = switch (query) {
                    case AlbumQuery album -> result.get("artist")
                            .flatMap(artist -> artist instanceof JsonObject named ? named.nonBlankString("name") : Optional.empty())
                            .filter(name -> MusicIdentity.same(name, album.artist()))
                            .flatMap(name -> result.nonBlankString("title"))
                            .filter(title -> MusicIdentity.same(MusicIdentity.cleanAlbum(title), album.album()))
                            .flatMap(title -> result.nonBlankString("cover_xl"));
                    case ArtistQuery artist -> result.nonBlankString("name")
                            .filter(name -> MusicIdentity.same(name, artist.artist()))
                            .flatMap(name -> result.nonBlankString("picture_xl"))
                            // Deezer's stand-in for an artist without a picture.
                            .filter(url -> !url.contains("/artist//"));
                };
                if (picture.isPresent()) {
                    return Optional.of(URI.create(picture.get()));
                }
            }
            return Optional.empty();
        } catch (JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Optional<byte[]> fetch(HttpClient client, URI picture) {
        try {
            HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(picture)
                    .timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            String type = response.headers().firstValue("Content-Type").orElse("");
            return response.statusCode() == 200 && type.startsWith("image/") && response.body().length > 0
                    ? Optional.of(response.body()) : Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    // -- the misses ---------------------------------------------------------------------

    private Path missesFile() {
        return folder.resolve("misses.json");
    }

    private synchronized void saveMisses() {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        misses.forEach((key, at) -> members.put(key, new JsonNumber(at)));
        try {
            Files.createDirectories(folder);
            Path partial = folder.resolve("misses.json.partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, missesFile(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep the covers not found: " + e.getMessage());
        }
    }

    private void readMisses() {
        if (!Files.isRegularFile(missesFile())) {
            return;
        }
        try {
            Json.parseObject(Files.readString(missesFile(), StandardCharsets.UTF_8)).members().forEach((key, value) -> {
                if (value instanceof JsonNumber(double at)) {
                    misses.put(key, (long) at);
                }
            });
        } catch (IOException | JsonException | RuntimeException e) {
            LOG.log(Level.INFO, () -> "Could not read the covers not found");
        }
    }
}

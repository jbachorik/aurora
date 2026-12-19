package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import mediacenter.config.TvSettings;
import mediacenter.json.Json;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * Internet radio end to end: a station directory and stations, all on this
 * machine, so that nothing goes out to the network.
 */
class RadioTest {

    /** The sound between two of the station's titles. */
    private static final byte[] FIRST = "ABCDEFGH".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SECOND = "IJKLMNOP".getBytes(StandardCharsets.US_ASCII);

    @TempDir
    Path temp;

    private HttpServer directory;
    private ServerSocket oldStation;
    private Thread oldStationThread;
    private TvServer server;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        // A station as the oldest answer: "ICY 200 OK", and a title every eight bytes.
        oldStation = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        oldStationThread = Thread.ofVirtual().start(this::answerAsAnOldStation);
        String stationAddress = "http://127.0.0.1:" + oldStation.getLocalPort() + "/stream";

        directory = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        int port = directory.getAddress().getPort();
        directory.createContext("/json/stations/search", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            String answer = query.contains("name=jazz")
                    ? "[" + station("jazz-1", "Jazz One", stationAddress, "MP3", 0, 1) + ","
                            + station("jazz-hls", "Jazz in parts", stationAddress, "AAC", 1, 1) + ","
                            + station("jazz-broken", "Jazz broken", stationAddress, "MP3", 0, 0) + "]"
                    : query.contains("tag=jazz") || !query.contains("name=") && !query.contains("tag=")
                            ? "[" + station("jazz-1", "Jazz One", stationAddress, "MP3", 0, 1) + ","
                                    + station("jazz-pls", "Jazz Two", "http://127.0.0.1:" + port + "/two.pls", "AAC",
                                            0, 1) + ","
                                    + station("jazz-ogg", "Jazz Ogg", stationAddress, "OGG", 0, 1) + "]"
                            : "[]";
            send(exchange, "application/json", answer.getBytes(StandardCharsets.UTF_8));
        });
        directory.createContext("/two.pls", exchange -> send(exchange, "audio/x-scpls",
                ("[playlist]\nNumberOfEntries=1\nFile1=" + stationAddress + "\nTitle1=Jazz Two\n")
                        .getBytes(StandardCharsets.UTF_8)));
        directory.start();

        Path music = temp.resolve("music");
        Files.createDirectories(music.resolve("Album"));
        Path state = temp.resolve("state");
        String config = """
                {
                  "mediaRoots": [{"name": "Music", "path": %s, "type": "music"}],
                  "stateDirectory": %s,
                  "server": {"bindAddress": "127.0.0.1", "port": 0},
                  "music": {"coverArt": false, "lyrics": false, "artistInfo": false, "smartSoundtrack": false,
                            "radioDirectoryUrl": "http://127.0.0.1:%d"}
                }
                """.formatted(quoted(music), quoted(state), port);
        server = new TvServer(TvSettings.fromJson(Json.parseObject(config), state));
        server.start();
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
        directory.stop(0);
        oldStation.close();
        oldStationThread.interrupt();
    }

    @Test
    @DisplayName("a music root starts with Radio, which keeps stations found in the directory")
    void findsAndKeepsStations() throws Exception {
        JsonObject root = list("Music");
        JsonObject first = root.objectArray("entries").getFirst();
        assertEquals(new JsonString("radio"), first.get("type").orElseThrow());
        assertEquals(new JsonString("Music/:radio"), first.get("path").orElseThrow());
        JsonObject radio = list("Music/:radio");
        assertEquals(List.of(), ids(radio));
        assertEquals(List.of("Music/:radio/:favorites", "Music/:radio/:popular"), radio.objectArray("entries").stream()
                .map(entry -> entry.string("path").orElseThrow()).toList(),
                "Favorites, empty, and with no albums labelled only the popular stations ready-made");
        assertEquals(List.of(), ids(list("Music/:radio/:favorites")));
        assertEquals(List.of("jazz-1", "jazz-pls"), ids(list("Music/:radio/:popular")));

        JsonObject found = list("Music/:radio/:find:jazz");
        assertEquals(List.of("jazz-1", "jazz-pls"), ids(found),
                "by name, then by tag; only working MP3 and AAC streams, not HLS, each once");
        assertEquals(new JsonString("Music/:radio"), found.get("parent").orElseThrow());
        assertFalse(found.objectArray("entries").getFirst().booleanValue("kept", true));

        assertEquals(200, post("/api/radio", "{\"keep\": \"jazz-pls\"}").statusCode());
        assertEquals(200, post("/api/radio", "{\"keep\": \"jazz-1\"}").statusCode());
        assertEquals(404, post("/api/radio", "{\"keep\": \"never-found\"}").statusCode());
        assertEquals(List.of("jazz-pls", "jazz-1"), ids(list("Music/:radio/:favorites")), "in the order they were kept");
        assertTrue(list("Music/:radio/:favorites").objectArray("entries").getFirst().booleanValue("kept", false));
        assertEquals(List.of(), ids(list("Music/:radio")), "kept in Favorites, not loose in Radio");
        assertEquals(new JsonString("Music/:radio"), list("Music/:radio/:favorites").get("parent").orElseThrow());

        assertEquals(200, post("/api/radio", "{\"drop\": \"jazz-pls\"}").statusCode());
        assertEquals(List.of("jazz-1"), ids(list("Music/:radio/:favorites")));
        assertEquals(1, Json.parseObject(Files.readString(temp.resolve("state").resolve(RadioStations.FILE)))
                .objectArray("stations").size(), "kept in the state folder");
    }

    @Test
    @DisplayName("a station plays through the server, its titles taken out of the sound and shown")
    void relaysAStation() throws Exception {
        list("Music/:radio/:find:jazz");
        assertEquals(404, get("/radio/stream?id=never-found").statusCode(), "no address but a station's is relayed");

        HttpResponse<byte[]> sound = get("/radio/stream?id=jazz-1");
        assertEquals(200, sound.statusCode());
        assertEquals("audio/mpeg", sound.headers().firstValue("Content-Type").orElseThrow());
        assertArrayEquals(concat(FIRST, SECOND), sound.body(), "the titles are not in the sound");
        assertEquals(Optional.of("Ąžuolas - Song"), playing("jazz-1"), "said in UTF-8");

        HttpResponse<byte[]> fromPlaylist = get("/radio/stream?id=jazz-pls");
        assertEquals(200, fromPlaylist.statusCode());
        assertArrayEquals(concat(FIRST, SECOND), fromPlaylist.body(), "the stream the playlist names");
        assertEquals(Optional.empty(), playing("jazz-ogg"));
    }

    @Test
    @DisplayName("a title in Latin-1 is read as Latin-1, and an empty one is none")
    void readsTitles() {
        assertEquals(Optional.of("Café - Olé"),
                RadioRelay.title("StreamTitle='Café - Olé';".getBytes(StandardCharsets.ISO_8859_1)));
        assertEquals(Optional.empty(), RadioRelay.title("StreamTitle='';\0\0\0".getBytes(StandardCharsets.ISO_8859_1)));
    }

    private void answerAsAnOldStation() {
        while (!oldStation.isClosed()) {
            try (Socket listener = oldStation.accept()) {
                InputStream in = listener.getInputStream();
                // The request, to its blank line.
                ByteArrayOutputStream request = new ByteArrayOutputStream();
                while (!request.toString(StandardCharsets.ISO_8859_1).endsWith("\r\n\r\n")) {
                    int next = in.read();
                    if (next < 0) {
                        break;
                    }
                    request.write(next);
                }
                boolean wantsTitles = request.toString(StandardCharsets.ISO_8859_1).contains("Icy-MetaData: 1");
                OutputStream out = listener.getOutputStream();
                out.write(("ICY 200 OK\r\ncontent-type: audio/mpeg\r\n"
                        + (wantsTitles ? "icy-metaint: 8\r\n" : "") + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(FIRST);
                byte[] title = "StreamTitle='Ąžuolas - Song';".getBytes(StandardCharsets.UTF_8);
                int blocks = (title.length + 15) / 16;
                out.write(blocks);
                out.write(title);
                out.write(new byte[blocks * 16 - title.length]);
                out.write(SECOND);
                out.write(0);
                out.flush();
            } catch (IOException e) {
                // Closed at the end of the test.
            }
        }
    }

    @Test
    @DisplayName("lists are made for the genres and languages most of the music is in")
    void listsForTheMusic() {
        List<SmartSoundtrack.Mood> labels = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            labels.add(album(List.of("hard rock", "Rock"), "english"));
        }
        for (int i = 0; i < 3; i++) {
            labels.add(album(List.of("irish folk"), "czech"));
        }
        labels.add(album(List.of("polka"), "german"));
        labels.add(album(List.of("instrumental music"), "instrumental"));
        assertEquals(List.of(new RadioShelves.Shelf("genre", "hard rock", 5), new RadioShelves.Shelf("genre", "rock", 5),
                new RadioShelves.Shelf("genre", "irish folk", 3), new RadioShelves.Shelf("language", "czech", 3)),
                RadioShelves.of(labels), "the most albums first; too few albums, English, or no words, no list");
        assertEquals("In Czech", RadioShelves.of(labels).getLast().title());
    }

    @Test
    @DisplayName("a genre of few stations takes in the broader one's, and a list is asked once a day")
    void broadensAndKeepsLists() {
        List<String> asked = new ArrayList<>();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-19T10:00:00Z"));
        Clock clock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        RadioDirectory directory = new RadioDirectory(path -> {
            asked.add(path);
            if (path.contains("tag=irish%20folk&")) {
                return Optional.of("[" + station("irish", "Irish", "http://irish/", "MP3", 0, 1) + "]");
            }
            if (path.contains("tag=folk&")) {
                return Optional.of("[" + station("folk", "Folk", "http://folk/", "MP3", 0, 1) + ","
                        + station("irish", "Irish", "http://irish/", "MP3", 0, 1) + "]");
            }
            return Optional.empty();
        }, clock);
        assertEquals(List.of("irish", "folk"), directory.genre("Irish folk").orElseThrow().stream()
                .map(RadioStation::id).toList(), "its own first, then the broader genre's, each once");
        assertEquals(2, asked.size());
        directory.genre("irish folk");
        assertEquals(2, asked.size(), "kept for a day");
        now.set(now.get().plus(RadioDirectory.LIST_KEPT).plus(Duration.ofMinutes(1)));
        directory.genre("irish folk");
        assertEquals(4, asked.size(), "asked again after a day");
        assertTrue(directory.language("czech").isEmpty(), "nothing where the directory does not answer");
    }

    @Test
    @DisplayName("music like artists is their albums' genres, and the model's for those not in the library")
    void stationsLikeArtists() throws Exception {
        assertEquals(List.of("Pink Martini", "Koop", "Moby"), RadioLikeness.names("like Pink Martini, Koop and Moby"));
        Map<String, SmartSoundtrack.Mood> labels = new LinkedHashMap<>();
        labels.put("Koop/(2002) - Waltz For Koop", album(List.of("nu jazz", "downtempo", "jazz"), "english"));
        labels.put("Koop/(2006) - Koop Islands", album(List.of("nu jazz", "downtempo", "electronic"), "english"));
        labels.put("Moby/Play", album(List.of("downtempo", "electronic", "trip hop"), "english"));
        List<String> asked = new ArrayList<>();
        JsonObject answer = Json.parseObject("{\"genres\": [\"Lounge\", \"easy listening\"]}");
        RadioLikeness likeness = new RadioLikeness(() -> labels, Optional.of((prompt, subject) -> {
            asked.add(prompt);
            return Optional.of(answer);
        }));

        RadioLikeness.Likeness koop = likeness.of("koop").orElseThrow();
        assertEquals(List.of("nu jazz", "downtempo"), koop.genres(),
                "the first genres count most; one on a single album of several is left out");
        assertEquals(List.of("koop"), koop.known());
        assertEquals(List.of(), asked, "what the library knows is not asked");
        assertEquals("downtempo", likeness.of("Waltz for Koop, Play").orElseThrow().genres().getFirst(),
                "an album's folder names it too");

        RadioLikeness.Likeness mixed = likeness.of("like Pink Martini, Koop").orElseThrow();
        assertEquals(List.of("Pink Martini"), mixed.asked());
        assertTrue(mixed.genres().containsAll(List.of("lounge", "nu jazz")), mixed.genres().toString());
        likeness.of("like Pink Martini, Koop");
        assertEquals(1, asked.size(), "an answer is kept");

        RadioLikeness alone = new RadioLikeness(() -> labels, Optional.empty());
        assertTrue(alone.of("Pink Martini").isEmpty(), "without the model, only the library is known");
    }

    @Test
    @DisplayName("several genres' stations are taken in turn")
    void mixesGenres() {
        RadioDirectory directory = new RadioDirectory(path -> Optional.of(path.contains("tag=lounge&")
                ? "[" + station("l1", "L1", "http://l1/", "MP3", 0, 1) + "," + station("l2", "L2", "http://l2/", "MP3", 0, 1) + "]"
                : "[" + station("d1", "D1", "http://d1/", "MP3", 0, 1) + "," + station("l1", "L1", "http://l1/", "MP3", 0, 1)
                        + "," + station("d3", "D3", "http://d3/", "MP3", 0, 1) + "]"));
        assertEquals(List.of("l1", "d1", "l2", "d3"), directory.genres(List.of("lounge", "downtempo")).orElseThrow()
                .stream().map(RadioStation::id).toList());
    }

    private static SmartSoundtrack.Mood album(List<String> genres, String language) {
        return new SmartSoundtrack.Mood(List.of("calm"), 2, genres, "1990s", language, List.of());
    }

    private static String station(String id, String name, String url, String codec, int hls, int working) {
        return """
                {"stationuuid": "%s", "name": "%s", "url": "%s", "url_resolved": "%s", "homepage": "",
                 "favicon": "", "country": "Here", "tags": "jazz", "codec": "%s", "bitrate": 128,
                 "hls": %d, "lastcheckok": %d}""".formatted(id, name, url, url, codec, hls, working);
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, String type, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private Optional<String> playing(String id) throws Exception {
        return Json.parseObject(new String(get("/api/radio?playing=" + id).body(), StandardCharsets.UTF_8))
                .string("title");
    }

    private static List<String> ids(JsonObject folder) {
        return folder.objectArray("entries").stream().filter(entry -> entry.string("type").orElse("").equals("station"))
                .map(entry -> entry.string("id").orElseThrow()).toList();
    }

    private JsonObject list(String path) throws Exception {
        HttpResponse<byte[]> response = get("/api/ls?path=" + URLEncoder.encode(path, StandardCharsets.UTF_8));
        assertEquals(200, response.statusCode(), path);
        return Json.parseObject(new String(response.body(), StandardCharsets.UTF_8));
    }

    private HttpResponse<byte[]> get(String pathAndQuery) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(pathAndQuery)).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> post(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private URI uri(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + server.port() + pathAndQuery);
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] both = new byte[first.length + second.length];
        System.arraycopy(first, 0, both, 0, first.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    private static String quoted(Path path) {
        return "\"" + path.toString().replace("\\", "\\\\") + "\"";
    }
}

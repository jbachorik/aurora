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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * What Wikipedia (free, no key) says about a music folder's artist: its
 * short description and the article's opening, and, where Ollama's model is
 * set up, a few facts it picked out of the whole article; kept on the
 * server's disk. An artist nothing was found for is asked about again only
 * after a while.
 */
final class ArtistInfo {

    private static final Logger LOG = Logger.getLogger(ArtistInfo.class.getName());

    static final Duration MISS_KEPT = Duration.ofDays(30);

    /** Lookups at once, to be gentle with Wikipedia. */
    static final int AT_ONCE = 2;

    /** How much of an article the model is given to pick facts from. */
    static final int ARTICLE_TOLD = 16_000;

    /** How much of the opening is kept. */
    static final int OPENING_KEPT = 1_500;

    static final int MOST_FACTS = 5;

    /** A description that says the page is about music, not a town or a word of the same name. */
    private static final Pattern MUSICAL = Pattern.compile("(?i)\\b(band|musician|singer|rapper|group|duo|trio|quartet"
            + "|composer|dj|disc jockey|orchestra|ensemble|songwriter|record producer|guitarist|pianist|vocalist"
            + "|drummer|bassist|violinist|saxophonist|trumpeter|cellist|conductor|choir|music|musical|recording artist"
            + "|hip hop|jazz|rock|pop|metal|punk|folk|electronic)\\b");

    /** The article's sections begin "== History ==" in its plain text. */
    private static final Pattern SECTION = Pattern.compile("\\n\\s*==[^=\\n].*?==\\s*\\n");

    /**
     * What is known of an artist.
     *
     * @param looking     whether it is still being looked up
     * @param title       the article's title
     * @param description its short description: "English heavy metal band"
     * @param opening     the article's opening paragraphs
     * @param facts       facts the model picked out of the article
     * @param url         the article
     */
    record Artist(boolean looking, String title, String description, String opening, List<String> facts, String url) {

        static final Artist LOOKING = new Artist(true, "", "", "", List.of(), "");
        static final Artist NONE = new Artist(false, "", "", "", List.of(), "");

        boolean found() {
            return !title.isEmpty();
        }
    }

    /** A page as Wikipedia gives it: its title, short description and plain text; empty if there is none. */
    record Page(String title, String description, String text, boolean disambiguation) {
    }

    @FunctionalInterface
    interface Encyclopedia {
        Optional<Page> page(String title);
    }

    /** Picks facts out of an article: the model's answer, {@code {"facts": [...]}}. */
    @FunctionalInterface
    interface FactPicker {
        Optional<JsonObject> answer(String prompt, String subject);
    }

    private final Path folder;
    private final Encyclopedia encyclopedia;
    private final Optional<FactPicker> picker;
    private final String articleBase;
    private final Clock clock;
    private final Set<String> looking = ConcurrentHashMap.newKeySet();
    private final Semaphore atOnce = new Semaphore(AT_ONCE);

    ArtistInfo(Path folder, Encyclopedia encyclopedia, Optional<FactPicker> picker, String articleBase, Clock clock) {
        this.folder = folder;
        this.encyclopedia = encyclopedia;
        this.picker = picker;
        this.articleBase = articleBase.replaceAll("/+$", "");
        this.clock = clock;
    }

    static ArtistInfo online(Path folder, URI base, Optional<FactPicker> picker, Clock clock) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        String root = base.toString().replaceAll("/+$", "");
        return new ArtistInfo(folder, title -> {
            String query = "/w/api.php?action=query&format=json&formatversion=2&redirects=1"
                    + "&prop=extracts%7Cdescription%7Cpageprops&explaintext=1&ppprop=disambiguation&titles="
                    + URLEncoder.encode(title, StandardCharsets.UTF_8);
            try {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(root + query))
                        .timeout(Duration.ofSeconds(20))
                        // Wikimedia asks clients to say what they are.
                        .header("User-Agent", "Aurora media center")
                        .GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                return response.statusCode() == 200 ? page(response.body()) : Optional.empty();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (IOException | RuntimeException e) {
                return Optional.empty();
            }
        }, picker, root + "/wiki/", clock);
    }

    /** The page in Wikipedia's answer, if it has one. */
    static Optional<Page> page(String body) {
        try {
            JsonObject answer = Json.parseObject(body);
            Optional<JsonValue> pages = answer.get("query").flatMap(query -> query instanceof JsonObject object
                    ? object.get("pages") : Optional.empty());
            if (pages.isEmpty() || !(pages.get() instanceof JsonArray list) || list.elements().isEmpty()
                    || !(list.elements().getFirst() instanceof JsonObject first) || first.get("missing").isPresent()
                    || first.get("invalid").isPresent()) {
                return Optional.empty();
            }
            boolean disambiguation = first.get("pageprops").filter(props -> props instanceof JsonObject object
                    && object.get("disambiguation").isPresent()).isPresent();
            return Optional.of(new Page(first.nonBlankString("title").orElse(""),
                    first.nonBlankString("description").orElse(""), first.nonBlankString("extract").orElse(""),
                    disambiguation));
        } catch (JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** The titles tried for an artist, the most particular first. */
    static List<String> titles(String artist) {
        return List.of(artist + " (band)", artist + " (musician)", artist + " (singer)", artist + " (rapper)",
                artist + " (group)", artist);
    }

    /** Whether a page is the artist's: one about music, not a list of the name's meanings. */
    static boolean musical(Page page) {
        if (page.disambiguation() || page.text().isBlank()) {
            return false;
        }
        if (MUSICAL.matcher(page.description()).find()) {
            return true;
        }
        // No short description: the opening says what it is about.
        return page.description().isBlank() && MUSICAL.matcher(opening(page.text())).find();
    }

    /** The paragraphs before the first section, at most {@link #OPENING_KEPT} long, cut at a sentence. */
    static String opening(String text) {
        var section = SECTION.matcher(text);
        String opening = (section.find() ? text.substring(0, section.start()) : text).strip();
        if (opening.length() <= OPENING_KEPT) {
            return opening;
        }
        String cut = opening.substring(0, OPENING_KEPT);
        int end = cut.lastIndexOf(". ");
        return end > OPENING_KEPT / 2 ? cut.substring(0, end + 1) : cut.strip() + "…";
    }

    static String factsPrompt(String artist, String article) {
        return "Below is the Wikipedia article about the musical artist \"" + artist + "\". Pick up to "
                + MOST_FACTS + " facts from it that a fan would enjoy as trivia: surprising, little-known or "
                + "memorable, not the plain summary of who they are. Use only what the article says, nothing "
                + "else you know. Each fact is one short sentence in English. Answer only with JSON: "
                + "{\"facts\": [\"...\"]}\n\nARTICLE:\n" + article;
    }

    /** The facts in the model's answer, each a sentence, at most {@link #MOST_FACTS}. */
    static List<String> facts(JsonObject answer) {
        List<String> facts = new ArrayList<>();
        answer.get("facts").ifPresent(value -> {
            if (value instanceof JsonArray list) {
                for (JsonValue fact : list.elements()) {
                    if (fact instanceof JsonString(String text) && !text.isBlank() && facts.size() < MOST_FACTS) {
                        facts.add(text.strip());
                    }
                }
            }
        });
        return List.copyOf(facts);
    }

    /**
     * What is kept about the artist, or, the first time, looked up in the
     * background while the page asks again.
     */
    Artist artist(String artist) {
        String key = artist.strip().toLowerCase(Locale.ROOT);
        if (key.isEmpty()) {
            return Artist.NONE;
        }
        if (looking.contains(key)) {
            return Artist.LOOKING;
        }
        Path file = folder.resolve(MusicCovers.name(key) + ".json");
        Optional<JsonObject> kept = read(file);
        if (kept.isPresent()) {
            boolean found = kept.get().nonBlankString("title").isPresent();
            long at = kept.get().get("at").map(value -> value instanceof JsonNumber(double millis) ? (long) millis : 0L)
                    .orElse(0L);
            if (found || clock.millis() - at < MISS_KEPT.toMillis()) {
                return of(kept.get());
            }
        }
        if (looking.add(key)) {
            Thread.ofVirtual().name("artist").start(() -> {
                atOnce.acquireUninterruptibly();
                try {
                    look(artist.strip(), file);
                } catch (RuntimeException e) {
                    LOG.log(Level.INFO, () -> "Could not look up " + artist + ": " + e.getMessage());
                } finally {
                    atOnce.release();
                    looking.remove(key);
                }
            });
        }
        return Artist.LOOKING;
    }

    private void look(String artist, Path file) {
        Optional<Page> found = Optional.empty();
        for (String title : titles(artist)) {
            found = encyclopedia.page(title).filter(ArtistInfo::musical);
            if (found.isPresent()) {
                break;
            }
        }
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("at", new JsonNumber(clock.millis()));
        found.ifPresent(page -> {
            members.put("title", new JsonString(page.title()));
            members.put("description", new JsonString(page.description()));
            members.put("opening", new JsonString(opening(page.text())));
            members.put("url", new JsonString(articleBase + "/" + page.title().replace(' ', '_')));
            String article = page.text().length() > ARTICLE_TOLD ? page.text().substring(0, ARTICLE_TOLD) : page.text();
            List<String> facts = picker.flatMap(model -> model.answer(factsPrompt(artist, article), artist))
                    .map(ArtistInfo::facts).orElse(List.of());
            members.put("facts", new JsonArray(facts.stream().<JsonValue>map(JsonString::new).toList()));
        });
        Optional<Page> chosen = found;
        LOG.info(() -> chosen.map(page -> "Found " + artist + " on Wikipedia: " + page.title())
                .orElse("Found nothing on Wikipedia for " + artist));
        try {
            Files.createDirectories(folder);
            Path partial = file.resolveSibling(file.getFileName() + ".partial");
            Files.writeString(partial, Json.write(new JsonObject(members)), StandardCharsets.UTF_8);
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.log(Level.INFO, () -> "Could not keep what was found about " + artist + ": " + e.getMessage());
        }
    }

    private static Artist of(JsonObject kept) {
        if (kept.nonBlankString("title").isEmpty()) {
            return Artist.NONE;
        }
        List<String> facts = new ArrayList<>();
        kept.get("facts").ifPresent(value -> {
            if (value instanceof JsonArray list) {
                list.elements().forEach(fact -> {
                    if (fact instanceof JsonString(String text)) {
                        facts.add(text);
                    }
                });
            }
        });
        return new Artist(false, kept.nonBlankString("title").orElse(""), kept.nonBlankString("description").orElse(""),
                opening(kept.nonBlankString("opening").orElse("")), List.copyOf(facts), kept.nonBlankString("url").orElse(""));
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
}

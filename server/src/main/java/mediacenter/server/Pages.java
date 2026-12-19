package mediacenter.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Which page an address is: the web app at {@code /}, for tablets, phones and
 * computers, and the television's page at {@code /tv/}.
 *
 * <p>A television asking for {@code /} is sent to {@code /tv/}: the Samsung
 * app already installed opens the server's root, and keeps working without
 * being installed again. The television's old addresses ({@code /settings},
 * {@code /app.js}, ...) still answer, for a page loaded before they moved.
 */
final class Pages {

    private Pages() {
    }

    /** Where the pages' files are, among the server's resources. */
    static final String RESOURCES = "/mediacenter/server/web/";

    /** The television's page. */
    static final String TV = "/tv/";

    /** What an address answers. */
    sealed interface Answer {
    }

    /** One of the pages' files, by its place under {@link #RESOURCES}. */
    record File(String resource) implements Answer {
    }

    /** Somewhere else. */
    record Redirect(String location) implements Answer {
    }

    /** Nothing here. */
    record Missing() implements Answer {
    }

    /** The browsers of televisions, as the television's page recognises them. */
    private static final Pattern TELEVISION = Pattern.compile("SMART-TV|Tizen|Web0S|webOS|HbbTV|BRAVIA|NetCast",
            Pattern.CASE_INSENSITIVE);

    private static final Map<String, String> FILES = Map.ofEntries(
            Map.entry("/", "app/index.html"),
            Map.entry("/index.html", "app/index.html"),
            Map.entry("/app/app.js", "app/app.js"),
            Map.entry("/app/style.css", "app/style.css"),
            Map.entry("/app/settings.js", "app/settings.js"),
            Map.entry(TV, "tv/index.html"),
            Map.entry(TV + "index.html", "tv/index.html"),
            Map.entry(TV + "app.js", "tv/app.js"),
            Map.entry(TV + "style.css", "tv/style.css"),
            Map.entry(TV + "settings", "tv/settings.html"),
            Map.entry(TV + "settings.js", "tv/settings.js"),
            Map.entry(TV + "keepawake.mp4", "tv/keepawake.mp4"),
            Map.entry(TV + "moods-photos.svg", "tv/moods-photos.svg"),
            Map.entry(TV + "moods-music.svg", "tv/moods-music.svg"),
            Map.entry(TV + "radio.svg", "tv/radio.svg"),
            // Where the television's files were before they moved.
            Map.entry("/app.js", "tv/app.js"),
            Map.entry("/style.css", "tv/style.css"),
            Map.entry("/settings.js", "tv/settings.js"),
            Map.entry("/keepawake.mp4", "tv/keepawake.mp4"));

    /** The pages' version, worked out once: it changes only with the server. */
    private static volatile String version;

    /**
     * A fingerprint of every page file: the same as long as the pages are, and
     * another the moment a deploy changes one of them, which is how a page
     * left open on a television knows to load itself again.
     */
    static String version() {
        String known = version;
        if (known == null) {
            known = fingerprint();
            version = known;
        }
        return known;
    }

    private static String fingerprint() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String file : new TreeSet<>(FILES.values())) {
                digest.update(file.getBytes(StandardCharsets.UTF_8));
                try (InputStream stream = Pages.class.getResourceAsStream(RESOURCES + file)) {
                    if (stream != null) {
                        digest.update(stream.readAllBytes());
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest(), 0, 8);
        } catch (IOException | NoSuchAlgorithmException e) {
            // No fingerprint: the pages never reload themselves, as before.
            return "unknown";
        }
    }

    static boolean television(String userAgent) {
        return userAgent != null && TELEVISION.matcher(userAgent).find();
    }

    /** What the address answers, for a browser of this user agent (which may be absent). */
    static Answer of(String path, String userAgent) {
        boolean television = television(userAgent);
        if (television && (path.equals("/") || path.equals("/index.html"))) {
            return new Redirect(TV);
        }
        String file = FILES.get(path);
        if (file != null) {
            return new File(file);
        }
        // Addresses are typed with a remote: near misses lead where they meant.
        String typed = path.toLowerCase(Locale.ROOT).replaceAll("/+$", "");
        if (typed.equals("/tv")) {
            return new Redirect(TV);
        }
        if (typed.equals("/settings") || typed.equals("/setting") || typed.equals("/tv/settings")
                || typed.equals("/tv/setting")) {
            return new Redirect(television || typed.startsWith("/tv") ? TV + "settings" : "/#/settings");
        }
        return new Missing();
    }
}

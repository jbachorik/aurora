package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PagesTest {

    @Test
    @DisplayName("the pages have one fingerprint, the same each time it is asked for")
    void fingerprint() {
        String version = Pages.version();
        assertTrue(version.matches("[0-9a-f]{16}"), version);
        assertEquals(version, Pages.version());
    }

    private static final String SAMSUNG = "Mozilla/5.0 (SMART-TV; LINUX; Tizen 7.0) AppleWebKit/537.36";
    private static final String IPAD = "Mozilla/5.0 (iPad; CPU OS 18_1 like Mac OS X) AppleWebKit/605.1.15";

    @Test
    @DisplayName("televisions are told apart from tablets and computers by their user agent")
    void recognisesTelevisions() {
        assertTrue(Pages.television(SAMSUNG));
        assertTrue(Pages.television("Mozilla/5.0 (Web0S; Linux/SmartTV) AppleWebKit/537.36"));
        assertFalse(Pages.television(IPAD));
        assertFalse(Pages.television(null));
    }

    @Test
    @DisplayName("the root is the web app, or the television's page for a television")
    void theRoot() {
        assertEquals(new Pages.File("app/index.html"), Pages.of("/", IPAD));
        assertEquals(new Pages.File("app/index.html"), Pages.of("/", null));
        assertEquals(new Pages.Redirect("/tv/"), Pages.of("/", SAMSUNG));
        assertEquals(new Pages.File("tv/index.html"), Pages.of("/tv/", SAMSUNG));
        assertEquals(new Pages.File("tv/index.html"), Pages.of("/tv/", IPAD));
    }

    @Test
    @DisplayName("every file an address names is among the resources")
    void everyFileIsThere() throws Exception {
        for (String path : new String[] {"/", "/app/app.js", "/app/style.css", "/app/settings.js", "/tv/",
                "/tv/app.js", "/tv/style.css", "/tv/settings", "/tv/settings.js", "/tv/keepawake.mp4", "/app.js",
                "/style.css", "/settings.js", "/keepawake.mp4"}) {
            Pages.File file = (Pages.File) Pages.of(path, null);
            try (InputStream stream = Pages.class.getResourceAsStream(Pages.RESOURCES + file.resource())) {
                assertFalse(stream == null, path + " is " + file.resource() + ", which is missing");
            }
        }
    }

    @Test
    @DisplayName("an address that is no page is missing")
    void missing() {
        assertEquals(new Pages.Missing(), Pages.of("/nowhere", IPAD));
    }
}

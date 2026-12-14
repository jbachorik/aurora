package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import mediacenter.json.JsonValue.JsonNull;
import mediacenter.json.JsonValue.JsonObject;

class FolderBrowserTest {

    @TempDir
    Path folder;

    @Test
    @DisplayName("the start lists the drives and the known places, with nowhere above it")
    void startListsDrivesAndPlaces() throws Exception {
        Path place = Files.createDirectories(folder.resolve("Shared"));
        FolderBrowser browser = new FolderBrowser(List.of(folder), List.of(place));

        JsonObject start = browser.browse("");

        assertEquals(List.of(folder.toString(), place.toString()), paths(start));
        assertEquals(JsonNull.INSTANCE, start.get("parent").orElseThrow());
    }

    @Test
    @DisplayName("a folder lists its folders by name, not its files nor the hidden ones")
    void listsFoldersOnly() throws Exception {
        Files.createDirectories(folder.resolve("movies"));
        Files.createDirectories(folder.resolve("Camera"));
        Files.createDirectories(folder.resolve(".git"));
        Files.createDirectories(folder.resolve("@eaDir"));
        Files.createDirectories(folder.resolve("#recycle"));
        Files.write(folder.resolve("film.mkv"), new byte[1]);
        FolderBrowser browser = new FolderBrowser(List.of(), List.of());

        JsonObject listing = browser.browse(folder.toString());

        assertEquals(List.of("Camera", "movies"), names(listing));
        assertEquals(folder.getParent().toString(), listing.string("parent").orElseThrow());
        assertEquals(folder.resolve("Camera").toString(), paths(listing).getFirst());
    }

    @Test
    @DisplayName("relative paths, files and missing folders cannot be browsed")
    void refusesWhatIsNotAFolder() throws Exception {
        Files.write(folder.resolve("film.mkv"), new byte[1]);
        FolderBrowser browser = new FolderBrowser(List.of(), List.of());

        assertThrows(FolderBrowser.NotAFolder.class, () -> browser.browse("movies"));
        assertThrows(FolderBrowser.NotAFolder.class, () -> browser.browse(folder.resolve("film.mkv").toString()));
        assertThrows(FolderBrowser.NotAFolder.class, () -> browser.browse(folder.resolve("nothing").toString()));
    }

    @Test
    @EnabledOnOs(value = OS.WINDOWS, disabledReason = "\\\\server\\share paths are Windows' own")
    @DisplayName("network paths give their share, once each; local paths none")
    void findsTheSharesOfNetworkPaths() {
        List<Path> shares = FolderBrowser.shares(List.of(
                Path.of("\\\\nas\\video\\movies"), Path.of("\\\\NAS\\video\\camera"), Path.of("\\\\nas\\music")));

        assertEquals(2, shares.size());
        assertTrue(shares.getFirst().toString().equalsIgnoreCase("\\\\nas\\video\\"), shares.toString());
        assertTrue(FolderBrowser.shares(List.of(Path.of("C:\\films"))).isEmpty());
    }

    private static List<String> names(JsonObject listing) {
        return listing.objectArray("entries").stream().map(entry -> entry.string("name").orElseThrow()).toList();
    }

    private static List<String> paths(JsonObject listing) {
        return listing.objectArray("entries").stream().map(entry -> entry.string("path").orElseThrow()).toList();
    }
}

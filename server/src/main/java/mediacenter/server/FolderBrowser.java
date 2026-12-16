package mediacenter.server;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import mediacenter.config.TvSettings;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonNull;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;

/**
 * The folders on the server's machine, for the settings page's folder picker.
 *
 * <p>The start lists the machine's drives and the network shares the settings
 * already name, such as {@code \\nas\video}: a share cannot be found by
 * looking, only typed or reached from a path that names it. Below that, a
 * folder lists the folders in it, never its files.
 */
final class FolderBrowser {

    /** More folders than this in one place are not sent: a picker could not show them anyway. */
    static final int MAX_FOLDERS = 2_000;

    private final Collection<Path> drives;
    private final Collection<Path> knownPlaces;

    FolderBrowser(Collection<Path> drives, Collection<Path> knownPlaces) {
        this.drives = List.copyOf(drives);
        this.knownPlaces = List.copyOf(knownPlaces);
    }

    /** The drives of this machine and the shares the settings name. */
    static FolderBrowser forSettings(TvSettings settings) {
        List<Path> drives = new ArrayList<>();
        FileSystems.getDefault().getRootDirectories().forEach(drives::add);
        List<Path> named = new ArrayList<>();
        settings.mediaRoots().forEach(root -> named.add(root.path()));
        named.addAll(settings.ingest().watchedFolders());
        if (settings.ingest().libraryRoot() != null) {
            named.add(settings.ingest().libraryRoot());
        }
        named.add(settings.stateDirectory());
        return new FolderBrowser(drives, shares(named));
    }

    /** The {@code \\server\share} each network path starts with. */
    static List<Path> shares(Collection<Path> paths) {
        Set<String> seen = new LinkedHashSet<>();
        List<Path> shares = new ArrayList<>();
        for (Path path : paths) {
            if (path == null) {
                continue;
            }
            Path root = path.getRoot();
            String text = root == null ? "" : root.toString();
            if (text.startsWith("\\\\") && seen.add(text.toLowerCase(Locale.ROOT))) {
                shares.add(root);
            }
        }
        return shares;
    }

    /** What the picker shows for a place: {@code ""} is the start. */
    JsonObject browse(String requested) throws NotAFolder {
        if (requested == null || requested.isBlank()) {
            List<Path> places = new ArrayList<>(drives);
            places.addAll(knownPlaces);
            return listing("", null, places.stream().map(place -> entry(place.toString(), place)).toList());
        }
        Path folder;
        try {
            folder = Path.of(requested.strip());
        } catch (InvalidPathException e) {
            throw new NotAFolder("That is not a path");
        }
        if (!folder.isAbsolute()) {
            throw new NotAFolder("A path to browse starts with a drive or a share, such as C:\\ or \\\\nas\\video");
        }
        if (!Files.isDirectory(folder)) {
            throw new NotAFolder("There is no folder at " + folder);
        }
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder, Files::isDirectory)) {
            for (Path child : stream) {
                if (isOrdinary(child) && children.size() < MAX_FOLDERS) {
                    children.add(child);
                }
            }
        } catch (IOException | SecurityException e) {
            throw new NotAFolder("The folder " + folder + " cannot be read");
        }
        children.sort(Comparator.comparing(child -> child.getFileName().toString().toLowerCase(Locale.ROOT)));
        Path parent = folder.getParent();
        return listing(folder.toString(), parent == null ? "" : parent.toString(),
                children.stream().map(child -> entry(child.getFileName().toString(), child)).toList());
    }

    /** Not the system's own folders, nor the ones a file manager hides. */
    private static boolean isOrdinary(Path child) {
        Path name = child.getFileName();
        if (name == null) {
            return false;
        }
        String text = name.toString();
        if (text.startsWith(".") || text.startsWith("$") || text.startsWith("@") || text.startsWith("#")) {
            return false;
        }
        try {
            // On Windows a hidden folder says so in its DOS attributes, which
            // Files.isHidden does not look at for folders; system folders and
            // the old links such as "Application Data" are marked the same way.
            DosFileAttributes dos = Files.readAttributes(child, DosFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return !dos.isHidden() && !dos.isSystem();
        } catch (UnsupportedOperationException e) {
            try {
                return !Files.isHidden(child);
            } catch (IOException ignored) {
                return true;
            }
        } catch (IOException e) {
            return true;
        }
    }

    private static JsonObject entry(String name, Path path) {
        Map<String, JsonValue> entry = new LinkedHashMap<>();
        entry.put("name", new JsonString(name));
        entry.put("path", new JsonString(path.toString()));
        return new JsonObject(entry);
    }

    private static JsonObject listing(String path, String parent, List<JsonObject> entries) {
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("path", new JsonString(path));
        body.put("parent", parent == null ? JsonNull.INSTANCE : new JsonString(parent));
        body.put("entries", new JsonArray(new ArrayList<JsonValue>(entries)));
        return new JsonObject(body);
    }

    /** A place that cannot be browsed, with a sentence the page can show. */
    static final class NotAFolder extends Exception {
        NotAFolder(String message) {
            super(message);
        }
    }
}

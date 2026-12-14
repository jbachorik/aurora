package mediacenter.server;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import mediacenter.config.TvSettings;
import mediacenter.media.MediaRoot;

/**
 * Maps the paths a client names onto the folders on disk, and refuses every
 * path that would lead anywhere else.
 *
 * <p>A client path is relative and uses forward slashes: {@code
 * Movies/Action}. The first segment names the media root, and the top level
 * lists the roots, even when there is only one, so that the top is always the
 * same place to start from. Below a root, what the client browses is the
 * hierarchy as it is on disk.
 */
final class Library {

    /**
     * @param relative the client's path, normalised
     * @param path     where that is on disk
     * @param root     whether this is a media root itself rather than something in one
     */
    record Location(String relative, Path path, boolean root) {

        String name() {
            int slash = relative.lastIndexOf('/');
            return slash < 0 ? relative : relative.substring(slash + 1);
        }

        /** The containing folder's client path; empty when this is the top. */
        Optional<String> parent() {
            if (relative.isEmpty()) {
                return Optional.empty();
            }
            int slash = relative.lastIndexOf('/');
            return Optional.of(slash < 0 ? "" : relative.substring(0, slash));
        }
    }

    private final TvSettings settings;

    Library(TvSettings settings) {
        this.settings = settings;
    }

    List<MediaRoot> roots() {
        return settings.mediaRoots();
    }

    /** The media root a client path is in: the one its first name is. */
    Optional<MediaRoot> rootOf(String clientPath) {
        String first = clientPath.contains("/") ? clientPath.substring(0, clientPath.indexOf('/')) : clientPath;
        return settings.mediaRoots().stream().filter(root -> root.displayName().equals(first)).findFirst();
    }

    /** Whether the top level is a list of roots rather than a folder of its own: always, now. */
    boolean topIsVirtual() {
        return true;
    }

    boolean isHidden(String folderName) {
        return settings.isHidden(folderName);
    }

    /**
     * Where a client path leads.
     *
     * @return empty for anything that is not a plain path inside a media root:
     *         a {@code ..}, a drive letter, a backslash, a hidden folder — and
     *         the virtual top level, which is not a folder on disk at all
     */
    Optional<Location> resolve(String clientPath) {
        Optional<List<String>> segments = segments(clientPath);
        if (segments.isEmpty()) {
            return Optional.empty();
        }
        List<String> names = segments.get();
        Path path;
        int first;
        if (topIsVirtual()) {
            if (names.isEmpty()) {
                return Optional.empty();
            }
            Optional<MediaRoot> root = settings.mediaRoots().stream()
                    .filter(candidate -> candidate.displayName().equals(names.getFirst()))
                    .findFirst();
            if (root.isEmpty()) {
                return Optional.empty();
            }
            path = root.get().path();
            first = 1;
        } else {
            path = settings.mediaRoots().getFirst().path();
            first = 0;
        }
        for (int i = first; i < names.size(); i++) {
            if (settings.isHidden(names.get(i))) {
                return Optional.empty();
            }
            path = path.resolve(names.get(i));
        }
        return Optional.of(new Location(String.join("/", names), path, names.size() == first));
    }

    /** A client path as it is inside its media root, without the root's name in front. */
    String withinRoot(String clientPath) {
        if (!topIsVirtual()) {
            return clientPath;
        }
        int slash = clientPath.indexOf('/');
        return slash < 0 ? "" : clientPath.substring(slash + 1);
    }

    /** A child's client path. */
    static String child(String parent, String name) {
        return parent.isEmpty() ? name : parent + "/" + name;
    }

    private static Optional<List<String>> segments(String clientPath) {
        List<String> names = new ArrayList<>();
        if (clientPath == null) {
            return Optional.of(names);
        }
        for (String segment : clientPath.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            if (segment.equals(".") || segment.equals("..")
                    || segment.indexOf('\\') >= 0 || segment.indexOf(':') >= 0
                    || segment.indexOf('\0') >= 0) {
                return Optional.empty();
            }
            names.add(segment);
        }
        return Optional.of(names);
    }
}

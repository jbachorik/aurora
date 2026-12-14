package mediacenter.server;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import mediacenter.media.AudioTags;
import mediacenter.media.AudioTags.Tags;

/**
 * Who and what a music folder or track is, for looking it up: from the tags
 * in its files where they say, else from the folders' names.
 */
final class MusicIdentity {

    /** An album, by its artist. */
    record Album(String artist, String album) {
    }

    /** A track, by its artist, perhaps on an album, and its tags' genre. */
    record Track(String artist, String title, Optional<String> album, Optional<String> genre) {
    }

    private static final Pattern YEAR_FIRST = Pattern.compile("^\\(?(?:19|20)\\d{2}\\)?\\s*[-–.]?\\s*");
    private static final Pattern BRACKETS = Pattern.compile("\\s*[\\[(][^\\])]*[\\])]\\s*");
    private static final Pattern ARTIST_DASH_ALBUM = Pattern.compile("^(.+?)\\s+[-–]\\s+(.+)$");

    private MusicIdentity() {
    }

    /** "2007 - Blackbird [US Edition]" is "Blackbird". */
    static String cleanAlbum(String folder) {
        String album = YEAR_FIRST.matcher(folder.strip()).replaceFirst("");
        String withoutBrackets = BRACKETS.matcher(album).replaceAll(" ").strip();
        return withoutBrackets.isEmpty() ? album.strip() : withoutBrackets;
    }

    /**
     * The album a folder of tracks holds.
     *
     * @param folders the folders from the root down to it, the root left out
     * @param firstTrack one of its tracks, whose tags are read
     */
    static Optional<Album> album(List<String> folders, Optional<Path> firstTrack) {
        Tags tags = firstTrack.map(AudioTags::read).orElse(Tags.NONE);
        if (tags.artist().isPresent() && tags.album().isPresent()) {
            return Optional.of(new Album(tags.artist().get(), cleanAlbum(tags.album().get())));
        }
        return fromFolders(folders);
    }

    static Optional<Album> fromFolders(List<String> folders) {
        if (folders.size() >= 2) {
            return Optional.of(new Album(folders.get(0), cleanAlbum(folders.get(folders.size() - 1))));
        }
        if (folders.size() == 1) {
            var parts = ARTIST_DASH_ALBUM.matcher(folders.get(0));
            if (parts.matches()) {
                return Optional.of(new Album(parts.group(1).strip(), cleanAlbum(parts.group(2))));
            }
        }
        return Optional.empty();
    }

    /** The artist a folder of folders is named after: one at the top of the root. */
    static Optional<String> artist(List<String> folders) {
        return folders.size() == 1 && !ARTIST_DASH_ALBUM.matcher(folders.get(0)).matches()
                ? Optional.of(folders.get(0)) : Optional.empty();
    }

    /** A track, from its tags or else its name and folders. */
    static Optional<Track> track(Path file, List<String> folders) {
        Tags tags = AudioTags.read(file);
        String fileName = file.getFileName().toString();
        Optional<Album> album = fromFolders(folders);
        Optional<String> artist = tags.artist().or(() -> album.map(Album::artist))
                .or(() -> folders.isEmpty() ? Optional.empty() : Optional.of(folders.get(0)));
        String title = tags.title().orElseGet(() -> MusicFiles.title(fileName, folders.reversed()));
        if (artist.isEmpty() || title.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new Track(artist.get(), title,
                tags.album().map(MusicIdentity::cleanAlbum).or(() -> album.map(Album::album)), tags.genre()));
    }

    /** Lower-case letters and digits only, for telling names apart from their spelling. */
    static String simple(String text) {
        return text.toLowerCase(Locale.ROOT).replace("&", "and").replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /** Whether two names are the same one, give or take punctuation, "The" or a part added. */
    static boolean same(String one, String other) {
        String a = simple(one).replaceFirst("^the", "");
        String b = simple(other).replaceFirst("^the", "");
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        return a.equals(b) || (Math.min(a.length(), b.length()) >= 4 && (a.contains(b) || b.contains(a)));
    }
}

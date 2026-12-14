package mediacenter.server;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import mediacenter.media.EpisodeOrder;
import mediacenter.media.VideoFiles;

/** Music files: which they are, what a track is called, and all of them below a folder in order. */
final class MusicFiles {

    /** What a television's browser plays. */
    static final Set<String> AUDIO_EXTENSIONS = Set.of("mp3", "m4a", "aac", "flac", "ogg", "oga", "opus", "wav");

    /** A track number before the name: "03 - ", "3. ", "03_", "1-03 ". */
    private static final Pattern LEADING_NUMBER = Pattern.compile("^(?:\\d{1,2}[-.])?\\d{1,3}(?:\\s*[-._)]\\s*|\\s+)");

    private MusicFiles() {
    }

    /** The first picture by name, for a music folder whose cover is not called a cover. */
    static Optional<String> anyPicture(Set<String> fileNames) {
        return fileNames.stream()
                .filter(name -> !name.startsWith("."))
                .filter(name -> Set.of("jpg", "jpeg", "png").contains(VideoFiles.extensionOf(name).toLowerCase(Locale.ROOT)))
                .min(EpisodeOrder.NATURAL);
    }

    /**
     * A track's title, leaving out a leading artist or album the folders
     * above it already name: "01-apocalyptica-grace.mp3" in "Apocalyptica" is "grace".
     */
    static String title(String fileName, List<String> folders) {
        String title = title(fileName);
        String plain = simple(title);
        for (String folder : folders) {
            String name = simple(folder);
            if (name.length() >= 2 && plain.startsWith(name)) {
                String rest = title.substring(Math.min(title.length(), prefixLength(title, name.length())))
                        .replaceFirst("^[\\s\\-–_.:]+", "");
                if (!rest.isBlank()) {
                    return rest.strip();
                }
            }
        }
        return title;
    }

    /** Lower case letters and digits only, for telling names apart from their punctuation. */
    private static String simple(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /** How far into the text its first letters and digits run to make up so many simple characters. */
    private static int prefixLength(String text, int simpleCharacters) {
        int seen = 0;
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetterOrDigit(text.charAt(i)) && ++seen == simpleCharacters) {
                return i + 1;
            }
        }
        return text.length();
    }

    static boolean isAudioFileName(String name) {
        return !name.startsWith(".") && AUDIO_EXTENSIONS.contains(VideoFiles.extensionOf(name).toLowerCase(Locale.ROOT));
    }

    /** "03 - Hope.flac" is "Hope", "01-apocalyptica-worlds_collide.mp3" is "apocalyptica worlds collide". */
    static String title(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String title = dot > 0 ? fileName.substring(0, dot) : fileName;
        String withoutNumber = LEADING_NUMBER.matcher(title).replaceFirst("");
        if (!withoutNumber.isBlank()) {
            title = withoutNumber;
        }
        if (!title.contains(" ")) {
            title = title.replace('_', ' ');
        }
        return title.strip();
    }

    /**
     * Every track below a folder, as paths relative to it with '/', in the
     * order the listings show them: a folder's own tracks by name, numbers
     * read as numbers, then its folders' in turn.
     *
     * @param hiddenFolder folder names never gone into
     */
    static List<String> below(Path folder, int depth, int most, Predicate<String> hiddenFolder) {
        List<String> tracks = new ArrayList<>();
        walk(folder, "", depth, most, hiddenFolder, tracks);
        return List.copyOf(tracks);
    }

    private static void walk(Path folder, String prefix, int depth, int most, Predicate<String> hiddenFolder,
            List<String> tracks) {
        List<String> files = new ArrayList<>();
        List<String> folders = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (Files.isDirectory(entry)) {
                    if (!name.startsWith(".") && !hiddenFolder.test(name)) {
                        folders.add(name);
                    }
                } else if (isAudioFileName(name)) {
                    files.add(name);
                }
            }
        } catch (IOException | RuntimeException e) {
            return;
        }
        files.sort(Comparator.comparing(name -> name, EpisodeOrder.NATURAL));
        for (String file : files) {
            if (tracks.size() >= most) {
                return;
            }
            tracks.add(prefix + file);
        }
        if (depth <= 0) {
            return;
        }
        folders.sort(Comparator.comparing(name -> name, EpisodeOrder.NATURAL));
        for (String name : folders) {
            if (tracks.size() >= most) {
                return;
            }
            walk(folder.resolve(name), prefix + name + "/", depth - 1, most, hiddenFolder, tracks);
        }
    }
}

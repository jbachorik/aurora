package mediacenter.ingest;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import mediacenter.config.TvSettings;
import mediacenter.media.VideoFiles;
import mediacenter.scrape.SeriesEvidenceCollector;
import mediacenter.scrape.SeriesMatcher;

/**
 * The library's folders as they are, read so that a new file can be put where
 * its kind already lives instead of somewhere made up.
 *
 * <p>Two things are read off the tree, both by listing folders and nothing
 * else:
 *
 * <ul>
 *   <li><b>series folders</b> — every folder directly under the series folder,
 *       and, where such a folder is a shelf of series rather than a series
 *       ({@code Series\Animakoseries\The Simpsons}), the folders one level
 *       further down;</li>
 *   <li><b>categories</b> — the places a title with no folder yet could go:
 *       the genre folders under the films folder, the series folder itself and
 *       its shelves.</li>
 * </ul>
 *
 * <p>Hidden folders and the ones the configuration excludes are never offered:
 * nothing is filed into personal recordings because a model thought it fit.
 */
final class LibraryTree {

    /** A folder that holds one series. */
    record SeriesFolder(String name, Path path) {
    }

    /**
     * A place new titles can be filed.
     *
     * @param label the path relative to the library, with forward slashes —
     *              how it is shown to the model and in reports
     */
    record Category(String label, Path path, boolean forSeries) {
    }

    private static final Pattern LEADING_NUMBER = Pattern.compile("^(\\D*?)(\\d{1,2})$");

    private final Path library;
    private final Path seriesRoot;
    private final Path moviesRoot;
    private final Predicate<String> skipped;
    private final List<SeriesFolder> series = new ArrayList<>();
    private final List<Category> categories = new ArrayList<>();

    private LibraryTree(TvSettings settings) {
        TvSettings.Ingest ingest = settings.ingest();
        this.library = ingest.libraryRoot();
        this.seriesRoot = library.resolve(ingest.seriesFolder());
        this.moviesRoot = library.resolve(ingest.moviesFolder());
        this.skipped = name -> settings.isHidden(name)
                || VideoFiles.isJunk(name)
                || ingest.excludedFolders().stream().anyMatch(name::equalsIgnoreCase);
    }

    /** Reads the tree. Folders that cannot be listed simply contribute nothing. */
    static LibraryTree read(TvSettings settings) {
        LibraryTree tree = new LibraryTree(settings);
        tree.readSeries();
        tree.readMovies();
        return tree;
    }

    Path library() {
        return library;
    }

    List<SeriesFolder> seriesFolders() {
        return List.copyOf(series);
    }

    List<Category> categories() {
        return List.copyOf(categories);
    }

    /**
     * The folder a series already has, found by its title alone — no model, no
     * database. Titles are compared the way the scraper's matcher compares
     * them: case, punctuation, a leading "The" and a trailing year do not count.
     */
    Optional<SeriesFolder> findSeries(String title) {
        String wanted = SeriesMatcher.normalize(title);
        if (wanted.isEmpty()) {
            return Optional.empty();
        }
        return series.stream()
                .filter(folder -> SeriesMatcher.normalize(folder.name()).equals(wanted))
                .findFirst();
    }

    Optional<Category> findCategory(String label) {
        String wanted = label.replace('\\', '/').replaceAll("^/+|/+$", "");
        return categories.stream().filter(category -> category.label().equalsIgnoreCase(wanted)).findFirst();
    }

    /**
     * Where an episode of the given season goes inside a series folder: the
     * season's existing folder; or, in a series that keeps seasons in folders,
     * a new one named the way its siblings are; or the series folder itself
     * when the series keeps all its episodes in one place.
     */
    static Path seasonFolder(Path seriesFolder, int season) {
        List<String> seasonNames = new ArrayList<>();
        for (String name : subfolders(seriesFolder)) {
            Optional<Integer> number = SeriesEvidenceCollector.seasonNumberOf(name);
            if (number.isPresent()) {
                if (number.get() == season) {
                    return seriesFolder.resolve(name);
                }
                seasonNames.add(name);
            }
        }
        if (seasonNames.isEmpty()) {
            // Flat series, or one that is new: a new series gets "Season NN"
            // from the caller, a flat one keeps its shape.
            return seriesFolder;
        }
        return seriesFolder.resolve(likeSibling(seasonNames.getFirst(), season));
    }

    /** "Season 1" begets "Season 7", "Season 01" begets "Season 07", "01" begets "07". */
    static String likeSibling(String siblingName, int season) {
        Matcher matcher = LEADING_NUMBER.matcher(siblingName.trim());
        if (!matcher.matches()) {
            return defaultSeasonName(season);
        }
        int width = matcher.group(2).length();
        return matcher.group(1) + String.format("%0" + width + "d", season);
    }

    static String defaultSeasonName(int season) {
        return String.format("Season %02d", season);
    }

    // -- reading -------------------------------------------------------------------

    private void readSeries() {
        if (!Files.isDirectory(seriesRoot)) {
            return;
        }
        categories.add(new Category(label(seriesRoot), seriesRoot, true));
        for (String name : subfolders(seriesRoot)) {
            if (skipped.test(name)) {
                continue;
            }
            Path folder = seriesRoot.resolve(name);
            List<String> children = subfolders(folder).stream().filter(child -> !skipped.test(child)).toList();
            if (isShelf(folder, children)) {
                categories.add(new Category(label(folder), folder, true));
                for (String child : children) {
                    series.add(new SeriesFolder(child, folder.resolve(child)));
                }
            } else {
                series.add(new SeriesFolder(name, folder));
            }
        }
    }

    /**
     * Whether a folder under the series folder is a shelf of series rather than
     * a series: it holds folders, none of them a season or numbered like one,
     * and no episodes of its own.
     */
    private static boolean isShelf(Path folder, List<String> children) {
        if (children.isEmpty()) {
            return false;
        }
        for (String child : children) {
            if (SeriesEvidenceCollector.seasonNumberOf(child).isPresent() || child.matches("^\\d{1,2}\\b.*")) {
                return false;
            }
        }
        return !holdsVideo(folder);
    }

    private void readMovies() {
        if (!Files.isDirectory(moviesRoot)) {
            return;
        }
        categories.add(new Category(label(moviesRoot), moviesRoot, false));
        for (String name : subfolders(moviesRoot)) {
            if (!skipped.test(name)) {
                categories.add(new Category(label(moviesRoot.resolve(name)), moviesRoot.resolve(name), false));
            }
        }
    }

    private String label(Path folder) {
        return library.relativize(folder).toString().replace('\\', '/');
    }

    private static List<String> subfolders(Path folder) {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder, Files::isDirectory)) {
            for (Path entry : stream) {
                names.add(entry.getFileName().toString());
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        names.sort(Comparator.comparing(String::toLowerCase));
        return names;
    }

    private static boolean holdsVideo(Path folder) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder)) {
            for (Path entry : stream) {
                if (VideoFiles.isVideoFileName(entry.getFileName().toString())) {
                    return true;
                }
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
        return false;
    }
}

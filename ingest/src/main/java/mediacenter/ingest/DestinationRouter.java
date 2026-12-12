package mediacenter.ingest;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import mediacenter.config.TvSettings;
import mediacenter.ingest.CategoryAdvisor.Advice;
import mediacenter.ingest.LibraryTree.Category;
import mediacenter.ingest.LibraryTree.SeriesFolder;
import mediacenter.media.VideoFiles;

/**
 * Decides where in the library a file goes — from the folders that are there.
 *
 * <ol>
 *   <li>An episode of a series that already has a folder goes into that
 *       folder, into its season. Nothing is asked of anyone: the title is
 *       matched against the folder names.</li>
 *   <li>Anything else is put to the adviser together with the categories the
 *       library has. Its answer is taken when it is sure enough.</li>
 *   <li>Otherwise the file goes to the inbox, to be filed by hand.</li>
 * </ol>
 *
 * <p>The file keeps its own name, with the extension of what it has become:
 * the library is browsed as it is on disk, and a renamed file is a file the
 * owner no longer recognises.
 */
final class DestinationRouter {

    /**
     * @param file       the full path of the converted file
     * @param reason     why there, for the report
     * @param inbox      whether this is the fallback rather than a real place
     * @param confidence how sure the decision is; 1 for a folder that was found
     */
    record Destination(Path file, String reason, boolean inbox, double confidence) {
    }

    private final LibraryTree tree;
    private final Optional<CategoryAdvisor> advisor;
    private final Path inbox;
    private final double threshold;

    DestinationRouter(TvSettings settings, LibraryTree tree, Optional<CategoryAdvisor> advisor) {
        this.tree = tree;
        this.advisor = advisor;
        this.inbox = tree.library().resolve(settings.ingest().inboxFolder());
        this.threshold = settings.ingest().confidenceThreshold();
    }

    /**
     * The series folder a name alone leads to, if there is one — which makes
     * the model and the database unnecessary for this file.
     */
    Optional<SeriesFolder> existingSeries(Identification identification) {
        return identification.kind() == Identification.Kind.SERIES
                ? tree.findSeries(identification.title())
                : Optional.empty();
    }

    Destination route(Identification identification, String sourceFileName) {
        String fileName = VideoFiles.withoutExtension(sourceFileName) + ".mp4";
        boolean series = identification.kind() == Identification.Kind.SERIES;

        Optional<SeriesFolder> existing = existingSeries(identification);
        if (existing.isPresent()) {
            int season = identification.episode().orElseThrow().season();
            Path folder = LibraryTree.seasonFolder(existing.get().path(), season);
            return new Destination(folder.resolve(fileName),
                    "existing series folder \"" + existing.get().name() + "\"", false, 1);
        }

        List<Category> suitable = tree.categories().stream()
                .filter(category -> category.forSeries() == series)
                .toList();
        Optional<Advice> advice = suitable.isEmpty()
                ? Optional.empty()
                : advisor.flatMap(adviser -> adviser.advise(
                        identification, sourceFileName, suitable.stream().map(Category::label).toList()));
        if (advice.isEmpty()) {
            return toInbox(fileName, advisor.isPresent() ? "no advice on where it belongs" : "no language model configured");
        }
        if (advice.get().confidence() < threshold) {
            return toInbox(fileName, String.format("\"%s\" suggested with confidence %.2f, below %.2f",
                    advice.get().category(), advice.get().confidence(), threshold));
        }
        Optional<Path> folder = categoryFolder(advice.get().category(), suitable);
        if (folder.isEmpty()) {
            return toInbox(fileName, "\"" + advice.get().category() + "\" is not a place in the library");
        }
        String reason = String.format("category \"%s\" (confidence %.2f)",
                advice.get().category(), advice.get().confidence());
        if (series) {
            // A series new to the library: its own folder, named by its title,
            // with a season folder like most of its neighbours have.
            Path seriesFolder = folder.get().resolve(safeName(identification.title()));
            int season = identification.episode().orElseThrow().season();
            return new Destination(
                    seriesFolder.resolve(LibraryTree.defaultSeasonName(season)).resolve(fileName),
                    "new series folder in " + reason, false, advice.get().confidence());
        }
        return new Destination(folder.get().resolve(fileName), reason, false, advice.get().confidence());
    }

    /**
     * The folder the advice names: an existing category, or a new one — but a
     * new one only directly inside the top folder of the right kind, so advice
     * can never lead out of the library or into a place of the wrong kind.
     */
    private Optional<Path> categoryFolder(String label, List<Category> suitable) {
        Optional<Category> existing = tree.findCategory(label)
                .filter(category -> suitable.stream().anyMatch(category::equals));
        if (existing.isPresent()) {
            return existing.map(Category::path);
        }
        Category top = suitable.getFirst();
        String wanted = label.replace('\\', '/').replaceAll("^/+|/+$", "");
        String prefix = top.label() + "/";
        if (!wanted.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return Optional.empty();
        }
        String name = wanted.substring(prefix.length());
        if (name.isBlank() || name.contains("/") || !safeName(name).equals(name) || name.startsWith("_")) {
            return Optional.empty();
        }
        return Optional.of(top.path().resolve(name));
    }

    private Destination toInbox(String fileName, String reason) {
        return new Destination(inbox.resolve(fileName), "inbox: " + reason, true, 0);
    }

    /** A title made fit to be a folder name on any filesystem. */
    static String safeName(String title) {
        String cleaned = title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        // Windows drops trailing dots and spaces from names; so does this.
        cleaned = cleaned.replaceAll("[. ]+$", "");
        return cleaned.equals(".") || cleaned.equals("..") || cleaned.isEmpty() ? "Untitled" : cleaned;
    }
}

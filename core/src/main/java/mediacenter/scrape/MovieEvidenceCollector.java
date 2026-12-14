package mediacenter.scrape;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Year;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import mediacenter.media.VideoFiles;

/**
 * Reads a folder into one {@link MovieEvidence} per film it holds, deciding on
 * the way whether it holds any films at all.
 *
 * <p>Usually that is one film in its own folder — "Blade Runner 2049 (2017)"
 * holding the video and perhaps its artwork, subtitles and extras folders —
 * but a trilogy nobody split apart shares its folder between several videos,
 * and each of those is its own film to identify, on the strength of its own
 * file name rather than the folder's. What disqualifies the whole folder is
 * being something else entirely: season folders (a series, wherever the
 * shelf put it), or no video at all (a folder that merely groups other
 * folders — whose own folders will be offered when they come on screen). An
 * episode tag disqualifies only the one video that carries it — a season
 * misfiled on a Movies shelf beside otherwise ordinary films.
 *
 * <p>A ripper's {@code sample.mkv} beside a film is ignored rather than
 * counted as a film of its own.
 */
public final class MovieEvidenceCollector {

    /** A parenthesised or bracketed year is a deliberate label; it wins outright. */
    private static final Pattern LABELLED_YEAR = Pattern.compile("[(\\[]((?:19|20)\\d{2})[)\\]]");

    /** A year standing alone between separators — the dotted-name convention. */
    /**
     * What marks a file as one piece of a title split across files: "CD2",
     * "Disc 1", "1.of.2", and in Russian "1-ja.serija.iz.4" (part 1 of 4).
     * Nothing else is called that.
     */
    private static final Pattern SPLIT_MARKER = Pattern.compile(
            "(?iu)(?:(?<![\\p{L}])(?:cd|disc|disk|dvd)[\\s._-]*\\d{1,2}(?!\\d))"
                    + "|(?:(?<!\\d)\\d{1,2}(?:-?[a-z]{1,2})?[\\s._-]*(?:seri[jy]?a[\\s._-]*)?(?:of|iz)"
                    + "[\\s._-]*\\d{1,2}(?!\\d))");

    /**
     * A name that is nothing but a part's number: "Part 4", "Teil 2", and the
     * Czech and Russian words for a part or an episode in Latin letters.
     * "Part 1" after a title is that film's name ("… Deathly Hallows Part 1"),
     * and does not count.
     */
    private static final Pattern BARE_PART = Pattern.compile(
            "(?iu)[\\s._-]*(?:part|pt|reel|teil|d[ií]l|[cč]ast|chast|seri[jy]?a)?[\\s._-]*\\d{1,2}[\\s._-]*");

    private static final Pattern DIGITS = Pattern.compile("\\d+");

    private static final Pattern BARE_YEAR = Pattern.compile("(?:^|[\\s._-])((?:19|20)\\d{2})(?=[\\s._-]|$)");

    private final MediaDurationProbe durationProbe;

    public MovieEvidenceCollector(MediaDurationProbe durationProbe) {
        this.durationProbe = durationProbe;
    }

    /**
     * The folder's evidence, one entry per film — usually one, several for a
     * trilogy sharing its folder — or empty when it holds no film at all, or
     * simply cannot be listed, which over a share is an ordinary day.
     */
    public List<MovieEvidence> collect(Path movieFolder) {
        Path folderName = movieFolder.getFileName();
        if (folderName == null) {
            return List.of();
        }

        List<String> videoNames = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(movieFolder)) {
            for (Path entry : stream) {
                Path entryName = entry.getFileName();
                if (entryName == null || VideoFiles.isJunk(entryName.toString())) {
                    continue;
                }
                String name = entryName.toString();
                if (Files.isDirectory(entry)) {
                    if (SeriesEvidenceCollector.seasonNumberOf(name).isPresent()) {
                        // Season folders mean a series, wherever the shelf put it.
                        return List.of();
                    }
                    continue;
                }
                if (VideoFiles.isVideoFileName(name) && !isSample(name)) {
                    videoNames.add(name);
                }
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }

        // A video carrying an episode tag is a season misfiled on this shelf,
        // not a film beside the others — it drops out on its own rather than
        // disqualifying films that sit next to it in the same folder. Sorted,
        // since a directory listing's own order is nobody's to rely on, and a
        // trilogy's numbering ("01 - …", "02 - …") reads the same way either
        // way.
        List<String> filmVideoNames = videoNames.stream()
                .filter(name -> EpisodeTags.parse(name).isEmpty())
                .sorted()
                .toList();
        if (filmVideoNames.isEmpty()) {
            // Zero is a grouping folder, or a flat season with nothing but
            // tagged episodes — neither holds a film to identify.
            return List.of();
        }
        // The folder's own year, when it is unambiguous, is a candidate hint
        // for every film in it; each video's own name is asked too, since a
        // shared folder's name — a trilogy's box title, say — rarely carries
        // one film's specific year.
        Optional<Integer> folderYear = yearHintOf(folderName.toString());
        if (partsOfOne(filmVideoNames)) {
            // "Part 1" to "Part 5" are one title cut into files: a name like
            // "Part 4" says nothing of which, and asked alone it finds some
            // other film. The folder's name is the title's, and the parts'
            // running times together are its length.
            String first = filmVideoNames.getFirst();
            return List.of(new MovieEvidence(
                    folderName.toString(),
                    first,
                    folderYear.or(() -> yearHintOf(first)),
                    totalDuration(movieFolder, filmVideoNames)));
        }
        List<MovieEvidence> evidence = new ArrayList<>();
        for (String videoName : filmVideoNames) {
            Optional<Integer> year = folderYear.or(() -> yearHintOf(videoName));
            // Asked last, once a video has qualified as a film: the probe
            // opens the file, and a name that never qualified deserves no I/O.
            evidence.add(new MovieEvidence(
                    folderName.toString(),
                    videoName,
                    year,
                    durationProbe.durationOf(movieFolder.resolve(videoName))));
        }
        return List.copyOf(evidence);
    }

    /**
     * Whether these videos are the numbered parts of one title: two or more,
     * named alike but for their numbers, and each either marked as a split
     * ("CD1", "1 of 2") or named by its number alone ("Part 4"). "Shrek 2"
     * beside "Shrek" is a sequel, and has neither.
     */
    static boolean partsOfOne(List<String> videoNames) {
        if (videoNames.size() < 2) {
            return false;
        }
        String pattern = null;
        for (String name : videoNames) {
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            if (!SPLIT_MARKER.matcher(stem).find() && !BARE_PART.matcher(stem).matches()) {
                return false;
            }
            String alike = DIGITS.matcher(name.toLowerCase(Locale.ROOT)).replaceAll("#");
            if (pattern == null) {
                pattern = alike;
            } else if (!pattern.equals(alike)) {
                return false;
            }
        }
        return true;
    }

    /** The parts' running times added up, or empty when any one is unknown. */
    private Optional<Duration> totalDuration(Path folder, List<String> videoNames) {
        Duration total = Duration.ZERO;
        for (String name : videoNames) {
            Optional<Duration> part = durationProbe.durationOf(folder.resolve(name));
            if (part.isEmpty()) {
                return Optional.empty();
            }
            total = total.plus(part.get());
        }
        return Optional.of(total);
    }

    /**
     * The release year a name carries, when it clearly carries one.
     *
     * <p>"(2017)" and "[2017]" are labels and always count. A bare year is
     * trusted only away from the front — "Blade.Runner.2049.2017" ends with
     * its year, while "2001 - A Space Odyssey" and "2012" <em>start</em> with
     * a title — and only when it could be a release year at all, which is how
     * the 2049 in the middle stays part of the title.
     */
    public static Optional<Integer> yearHintOf(String name) {
        Matcher labelled = LABELLED_YEAR.matcher(name);
        if (labelled.find()) {
            return Optional.of(Integer.parseInt(labelled.group(1)))
                    .filter(MovieEvidenceCollector::isPlausibleReleaseYear);
        }
        Matcher bare = BARE_YEAR.matcher(name);
        Integer last = null;
        while (bare.find()) {
            if (bare.start(1) == 0) {
                continue;
            }
            int year = Integer.parseInt(bare.group(1));
            if (isPlausibleReleaseYear(year)) {
                last = year;
            }
        }
        return Optional.ofNullable(last);
    }

    /** Cinema has a first year, and next year's releases already leak online. */
    private static boolean isPlausibleReleaseYear(int year) {
        return year >= 1930 && year <= Year.now().getValue() + 1;
    }

    /** The preview file a ripper leaves beside the film. */
    public static boolean isSample(String videoFileName) {
        String base = VideoFiles.withoutExtension(videoFileName).toLowerCase(Locale.ROOT);
        return base.equals("sample") || base.startsWith("sample-") || base.startsWith("sample.")
                || base.endsWith("-sample") || base.endsWith(".sample");
    }
}

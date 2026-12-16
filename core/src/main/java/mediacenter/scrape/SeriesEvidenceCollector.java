package mediacenter.scrape;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import mediacenter.media.EpisodeOrder;
import mediacenter.media.VideoFiles;

/**
 * Reads a folder into {@link SeriesEvidence}, deciding on the way whether it
 * is a series folder at all.
 *
 * <p>Two layouts are read, because both are common:
 *
 * <ul>
 *   <li>season folders — {@code Season 1}, {@code S02}, {@code Series 3}, or a
 *       bare {@code 1} — each holding that season's episodes;
 *   <li>a flat folder of episode files, whose season numbers come from their
 *       {@code SxxEyy} tags, or read as season one when the files carry only a
 *       "01 - " ordering prefix.
 * </ul>
 *
 * <p>A folder with neither yields nothing, which is the collector's way of
 * saying "not a series" — a folder that merely groups other folders, or a
 * shelf of films, is skipped before any network service is asked about it.
 * Every listing here blocks and belongs off the JavaFX thread.
 */
public final class SeriesEvidenceCollector {

    /** How many episode file names are quoted to the title-guessing model. */
    private static final int SAMPLE_LIMIT = 5;

    /**
     * {@code Season 1}, {@code S01}, {@code Series 2}, {@code Staffel 3}, or a
     * bare number. Anchored to the whole name: "Season 1 Extras" is a folder of
     * extras, and counting it as the season would poison the cross-check.
     */
    private static final Pattern SEASON_FOLDER = Pattern.compile(
            "(?i)^(?:season|series|staffel|s)[\\s._-]*(\\d{1,2})$|^(\\d{1,2})$");

    /**
     * A season named inside a longer folder name, word first or number first:
     * "Show Season 2 1080p", "01 Ordinatory.(1.sezon.01-20.serii)", "Řada 3".
     */
    private static final Pattern SEASON_IN_NAME = Pattern.compile(
            "(?iu)(?<![\\p{L}\\p{N}])(?:season|series|staffel|saison|sezon|sezona|sezóna|řada|rada|série|serie"
                    + "|séria|seria|temporada|stagione|seizoen)\\.?[\\s._-]*(\\d{1,2})(?!\\p{N})"
                    + "|(?<![\\p{L}\\p{N}])(\\d{1,2})[\\s._-]*(?:season|sezon|sezona|sezóna|saison|staffel|řada|rada"
                    + "|série|séria|seria)(?![\\p{L}])"
                    // "Ordinatory.s7.2012.SATRip": a season, where "s07e01" is an episode.
                    + "|(?<![\\p{L}\\p{N}])s(\\d{1,2})(?![\\p{L}\\p{N}])");

    /** A folder of extras beside the seasons, whatever season it names. */
    private static final Pattern EXTRAS = Pattern.compile(
            "(?iu)(?<![\\p{L}])(?:extras?|bonus|specials?|featurettes?|behind|making)(?![\\p{L}])");

    /**
     * The folder's evidence, or empty when it does not read as a series —
     * or simply cannot be listed, which over a share is an ordinary day.
     */
    public Optional<SeriesEvidence> collect(Path seriesFolder) {
        Path folderName = seriesFolder.getFileName();
        if (folderName == null) {
            // A filesystem root is a disk, not a series.
            return Optional.empty();
        }

        List<Path> seasonFolders = new ArrayList<>();
        List<String> otherFolders = new ArrayList<>();
        List<String> looseVideoNames = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(seriesFolder)) {
            for (Path entry : stream) {
                Path entryName = entry.getFileName();
                if (entryName == null || VideoFiles.isJunk(entryName.toString())) {
                    continue;
                }
                if (Files.isDirectory(entry)) {
                    if (seasonWithin(entryName.toString()).isPresent()) {
                        seasonFolders.add(entry);
                    } else if (!EXTRAS.matcher(entryName.toString()).find()) {
                        otherFolders.add(entryName.toString());
                    }
                } else if (VideoFiles.isVideoFileName(entryName.toString())) {
                    looseVideoNames.add(entryName.toString());
                }
            }
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }

        TreeMap<Integer, Integer> episodesPerSeason = new TreeMap<>();
        List<String> samples = new ArrayList<>();
        for (Path seasonFolder : seasonFolders) {
            int season = seasonWithin(seasonFolder.getFileName().toString()).orElseThrow();
            int episodes = countEpisodes(seasonFolder, samples);
            if (episodes > 0) {
                // Two folders can name the same season ("S01" and "Season 1");
                // merging keeps the count honest instead of losing one of them.
                episodesPerSeason.merge(season, episodes, Integer::sum);
            }
        }

        // Loose files beside (or instead of) season folders: their tags say which
        // season they belong to, and a bare ordering prefix reads as season one.
        // The looser readings ("Show 201 Title", "Řada 1 díl 3") count only when
        // every file reads as a place in the run, so one film with a number in
        // its name does not make a folder a series.
        boolean run = EpisodeOrder.isRun(looseVideoNames);
        for (String name : looseVideoNames) {
            Optional<Integer> season = EpisodeTags.parse(name)
                    .map(EpisodeTags.SeasonEpisode::season)
                    .or(() -> EpisodeTags.parseOrderingPrefix(name).map(ignored -> 1))
                    .or(() -> run ? EpisodeOrder.position(name).map(EpisodeOrder.Position::season) : Optional.empty());
            if (season.isPresent()) {
                episodesPerSeason.merge(season.get(), 1, Integer::sum);
                if (samples.size() < SAMPLE_LIMIT) {
                    samples.add(name);
                }
            }
        }

        if (episodesPerSeason.isEmpty()) {
            return Optional.empty();
        }
        List<String> seasonNames = seasonFolders.stream().map(folder -> folder.getFileName().toString()).sorted().toList();
        return Optional.of(new SeriesEvidence(folderName.toString(), episodesPerSeason, samples, seasonNames,
                otherFolders.stream().sorted().toList()));
    }

    /** The number in a season folder's name, or empty when it is not one. */
    public static Optional<Integer> seasonNumberOf(String folderName) {
        Matcher matcher = SEASON_FOLDER.matcher(folderName.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }
        return Optional.of(Integer.parseInt(matcher.group(1) != null ? matcher.group(1) : matcher.group(2)));
    }

    /**
     * The season a folder inside a series names, its whole name or a part:
     * "Season 1", and also "01 Ordinatory.(1.sezon.01-20.serii)". Looser than
     * {@link #seasonNumberOf}, so meant for folders already inside a series: a
     * download named "Chernobyl.Season.1.1080p" on a shelf is a title.
     */
    public static Optional<Integer> seasonWithin(String folderName) {
        String name = folderName.trim();
        Optional<Integer> exact = seasonNumberOf(name);
        if (exact.isPresent()) {
            return exact;
        }
        if (EXTRAS.matcher(name).find()) {
            return Optional.empty();
        }
        Matcher inName = SEASON_IN_NAME.matcher(name);
        if (inName.find()) {
            String number = inName.group(1) != null ? inName.group(1)
                    : inName.group(2) != null ? inName.group(2) : inName.group(3);
            return Optional.of(Integer.parseInt(number));
        }
        return Optional.empty();
    }

    /** Counts a season folder's videos, quoting the first few names as samples. */
    private static int countEpisodes(Path seasonFolder, List<String> samples) {
        int episodes = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(seasonFolder)) {
            for (Path entry : stream) {
                Path entryName = entry.getFileName();
                if (entryName == null || !VideoFiles.isVideoFileName(entryName.toString())) {
                    continue;
                }
                if (Files.isRegularFile(entry)) {
                    episodes++;
                    if (samples.size() < SAMPLE_LIMIT) {
                        samples.add(entryName.toString());
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // An unreadable season contributes nothing; the seasons that could
            // be read still make their case.
            return 0;
        }
        return episodes;
    }
}

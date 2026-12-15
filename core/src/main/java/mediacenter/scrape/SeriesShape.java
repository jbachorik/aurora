package mediacenter.scrape;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Whether a folder on a shelf of series is one series or a collection that
 * groups several: "Animated" holding "Orbit Street", "The Lamplighters" and a
 * "Lesnye.druzya.S01-16" whose name happens to read as a season.
 *
 * <p>Only a folder with two or more folders inside, some of which are not
 * seasons, is in question; a folder of seasons, or of episodes, is a series
 * as before. The decision model is asked where one is set up, and its answer
 * stands when it is sure. Otherwise the folders inside are counted: more
 * folders that are not seasons than seasons make a collection.
 */
public final class SeriesShape {

    private static final Logger LOG = Logger.getLogger(SeriesShape.class.getName());

    /** How many folder names are quoted to the model; past these the pattern is plain. */
    static final int FOLDERS_QUOTED = 25;

    private SeriesShape() {
    }

    /** Whether the folders inside make the question worth asking at all. */
    public static boolean inQuestion(SeriesEvidence evidence) {
        return !evidence.otherFolders().isEmpty()
                && evidence.seasonFolders().size() + evidence.otherFolders().size() >= 2;
    }

    /** True when the folder groups different titles rather than holding one series. */
    public static boolean isCollection(SeriesEvidence evidence, Optional<MatchReferee> referee) {
        if (!inQuestion(evidence)) {
            return false;
        }
        Optional<Boolean> oneSeries = referee.flatMap(model -> model.isOneSeries(describe(evidence)));
        if (oneSeries.isPresent()) {
            LOG.log(Level.FINE, () -> "The decision model reads \"" + evidence.folderName() + "\" as "
                    + (oneSeries.get() ? "one series" : "a collection"));
            return !oneSeries.get();
        }
        return evidence.otherFolders().size() > evidence.seasonFolders().size();
    }

    /** What the folder holds, for the model. */
    static String describe(SeriesEvidence evidence) {
        StringBuilder text = new StringBuilder("A folder named \"").append(evidence.folderName())
                .append("\" on a shelf of TV series.");
        List<String> folders = new ArrayList<>(evidence.seasonFolders());
        folders.addAll(evidence.otherFolders());
        folders.sort(String.CASE_INSENSITIVE_ORDER);
        text.append(" The folders inside it: ")
                .append(String.join("; ", folders.stream().limit(FOLDERS_QUOTED).toList()));
        if (folders.size() > FOLDERS_QUOTED) {
            text.append("; and ").append(folders.size() - FOLDERS_QUOTED).append(" more");
        }
        text.append('.');
        // What the code reads in these names, the model should read too.
        text.append(" A folder named like \"Show.S01-16\" from a Russian rip holds episodes 1 to 16 of one show,"
                + " not its first season; folders named after different shows make a collection.");
        if (!evidence.sampleEpisodeNames().isEmpty()) {
            text.append(" Some of the video files: ")
                    .append(String.join("; ", evidence.sampleEpisodeNames())).append('.');
        }
        return text.toString();
    }
}

package mediacenter.server;

import java.util.regex.Pattern;

/** Telling a season's folder by its name, as the television's page does. */
final class Seasons {

    /** The names a season's folder goes by; the same words the television's page knows. */
    private static final Pattern SEASON_NAME = Pattern.compile(
            "(?:^|[^\\p{L}])(?:(?:season|series|serie|série|saison|staffel|temporada|stagione|sezona|sezóna|řada)"
                    + "[\\s._-]*|s)\\d{1,2}(?!\\d)"
                    + "|(?:^|\\s)\\d{1,2}\\.?\\s*(?:řada|serie|série|season|staffel)"
                    + "|^\\s*\\d{1,2}\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private Seasons() {
    }

    /** Whether a folder of this name is a season of the series it is in. */
    static boolean isSeason(String name) {
        return SEASON_NAME.matcher(name).find();
    }
}

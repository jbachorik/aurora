package mediacenter.media;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import mediacenter.scrape.EpisodeTags;

/**
 * The order videos are watched in.
 *
 * <p>A folder whose every video names its place, by a tag such as
 * {@code S01E02} or {@code 1x02}, a word such as "Episode 2", "díl 2",
 * "Tom 2" or "1. díl", a leading "02 - ", a "- 001 -" between dashes, three
 * digits such as "201" (season 2, episode 1), or a bare "S07" with no
 * episode after it, is a run of episodes: it is ordered by season and episode,
 * and one finished episode leads to the next. Anything else is ordered by
 * name, with the numbers in names compared as numbers, so that "Part 9" comes
 * before "Part 10" and "Season 2" before "Season 10".
 */
public final class EpisodeOrder {

    /** Where a video stands in its series. A name that gives no season is in the first. */
    public record Position(int season, int episode) {
    }

    private static final Comparator<Position> POSITIONS =
            Comparator.comparingInt(Position::season).thenComparingInt(Position::episode);

    /**
     * "Series 1 - Episode 3", "Season 2 Ep. 4", "Řada 1 díl 3", "Folge 12". Not
     * "Part 2", which is mostly half of a two-part episode, not its number.
     */
    private static final Pattern EPISODE_WORD = Pattern.compile(
            "(?iu)(?:(?<![\\p{L}\\p{N}])(?:season|series|serie|saison|staffel|řada|rada|sezóna|sezona|séria|seria)"
                    + "\\.?[\\s._-]*(\\d{1,2})[\\s._,-]*)?"
                    + "(?<![\\p{L}\\p{N}])(?:episode|episoda|epizoda|epizóda|ep|díl|dil|folge|vypusk|выпуск|tom|том)"
                    + "\\.?[\\s._#-]*(\\d{1,3})(?!\\p{N})");

    /** The number before the word: "1. díl", "(01.serija)", "3. Folge". */
    private static final Pattern NUMBER_THEN_WORD = Pattern.compile(
            "(?iu)(?<![\\p{L}\\p{N}])(\\d{1,3})\\s*[._-]?\\s*(?:díl|dil|epizoda|epizóda|episoda"
                    + "|serija|seriya|серия|folge|episode)(?![\\p{L}])");

    /**
     * "Tom And Rex - 001 - First Chase": a number between dashes,
     * read as an episode when it cannot be "season, episode" in three digits —
     * two digits or fewer, or three with a leading zero.
     */
    private static final Pattern BETWEEN_DASHES = Pattern.compile(
            "(?<=\\s-\\s)(\\d{1,2}|0\\d{2})(?=\\s-\\s)");

    /**
     * "Lesnye.druzya.S07.1969-1986": a bare S and a number, no episode after it,
     * which a good many Russian rips use for the episode ("serija"). The
     * loosest reading of all, so it counts only where every video has a place.
     */
    private static final Pattern BARE_S = Pattern.compile("(?i)(?<![\\p{L}\\p{N}])s(\\d{1,2})(?![\\p{L}\\p{N}])");

    /** "Show 201 Title": season 2, episode 1, in three digits standing alone. */
    private static final Pattern THREE_DIGITS = Pattern.compile("(?<![\\p{L}\\p{N}])([1-9])(\\d{2})(?![\\p{L}\\p{N}])");

    private static final Pattern NUMBER_OR_TEXT = Pattern.compile("\\d+|\\D+");

    /** Names compared with the numbers in them read as numbers, case aside. */
    public static final Comparator<String> NATURAL = EpisodeOrder::compareNaturally;

    private EpisodeOrder() {
    }

    /** Where a file name says it stands in a series, if it says so. */
    public static Optional<Position> position(String fileName) {
        Optional<EpisodeTags.SeasonEpisode> tag = EpisodeTags.parse(fileName);
        if (tag.isPresent()) {
            return Optional.of(new Position(tag.get().season(), tag.get().episode()));
        }
        Matcher word = EPISODE_WORD.matcher(fileName);
        if (word.find()) {
            int season = word.group(1) == null ? 1 : Integer.parseInt(word.group(1));
            return Optional.of(new Position(season, Integer.parseInt(word.group(2))));
        }
        Matcher numberFirst = NUMBER_THEN_WORD.matcher(fileName);
        if (numberFirst.find()) {
            return Optional.of(new Position(1, Integer.parseInt(numberFirst.group(1))));
        }
        Optional<Integer> prefix = EpisodeTags.parseOrderingPrefix(fileName);
        if (prefix.isPresent()) {
            return Optional.of(new Position(1, prefix.get()));
        }
        Matcher dashed = BETWEEN_DASHES.matcher(fileName);
        if (dashed.find()) {
            return Optional.of(new Position(1, Integer.parseInt(dashed.group(1))));
        }
        // The loosest last: they count only where every video has a place.
        Matcher digits = THREE_DIGITS.matcher(fileName);
        if (digits.find()) {
            return Optional.of(new Position(Integer.parseInt(digits.group(1)), Integer.parseInt(digits.group(2))));
        }
        Matcher bare = BARE_S.matcher(fileName);
        if (bare.find()) {
            return Optional.of(new Position(1, Integer.parseInt(bare.group(1))));
        }
        return Optional.empty();
    }

    /** Whether these video names are one run of episodes: two or more, each naming its place. */
    public static boolean isRun(List<String> fileNames) {
        return fileNames.size() >= 2 && fileNames.stream().allMatch(name -> position(name).isPresent());
    }

    /** Sorts in place: by episode when the names are a run, otherwise naturally by name. */
    public static <T> void sort(List<T> items, Function<T, String> name) {
        List<String> names = new ArrayList<>(items.size());
        items.forEach(item -> names.add(name.apply(item)));
        Comparator<T> byName = Comparator.comparing(name, NATURAL);
        if (isRun(names)) {
            items.sort(Comparator.<T, Position>comparing(item -> position(name.apply(item)).orElseThrow(), POSITIONS)
                    .thenComparing(byName));
        } else {
            items.sort(byName);
        }
    }

    private static int compareNaturally(String left, String right) {
        Matcher a = NUMBER_OR_TEXT.matcher(left);
        Matcher b = NUMBER_OR_TEXT.matcher(right);
        while (true) {
            boolean moreA = a.find();
            boolean moreB = b.find();
            if (!moreA || !moreB) {
                if (moreA != moreB) {
                    return moreA ? 1 : -1;
                }
                break;
            }
            String partA = a.group();
            String partB = b.group();
            boolean numberA = Character.isDigit(partA.charAt(0));
            boolean numberB = Character.isDigit(partB.charAt(0));
            int order;
            if (numberA && numberB) {
                order = compareNumbers(partA, partB);
            } else {
                order = String.CASE_INSENSITIVE_ORDER.compare(partA, partB);
            }
            if (order != 0) {
                return order;
            }
        }
        // Equal but for case or leading zeros: still one order, every time.
        int order = String.CASE_INSENSITIVE_ORDER.compare(left, right);
        return order != 0 ? order : left.compareTo(right);
    }

    /** Digits of any length, compared as numbers: leading zeros aside, the longer is larger. */
    private static int compareNumbers(String a, String b) {
        String x = stripZeros(a);
        String y = stripZeros(b);
        if (x.length() != y.length()) {
            return Integer.compare(x.length(), y.length());
        }
        return x.compareTo(y);
    }

    private static String stripZeros(String digits) {
        int i = 0;
        while (i < digits.length() - 1 && digits.charAt(i) == '0') {
            i++;
        }
        return digits.substring(i);
    }
}

package mediacenter.server;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import mediacenter.media.EpisodeOrder;
import mediacenter.scrape.EpisodeTags;

/**
 * Where an episode's file name says it stands, read every way it can be,
 * most likely first, for the episode guide to confirm one.
 *
 * <p>Beyond the tags everyone reads ({@code S01E02}, {@code 1x02}, "Episode
 * 2"), a file in a season folder is read against that season's number:
 * "lamplighters.1413" in "Season 14" is its 13th episode, as are "the.lamplighters.14
 * 13" and "S14 13". And a number that is no episode of its season may count
 * from the first episode of the series: "Ordinatory.121" is the 121st.
 */
final class EpisodeReading {

    /**
     * A number standing alone, two or three digits: not part of a word or a
     * tag such as "S12", nor a resolution such as "720p", nor a year.
     */
    private static final Pattern STANDALONE_NUMBER = Pattern.compile("(?<![\\p{L}\\d])(\\d{2,3})(?![\\p{L}\\d])");

    /** Where the release's noise begins: quality, source, codec, language or group. */
    private static final Pattern NOISE = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(?:\\d{3,4}[pi]|[248]k|uhd|hdr\\d*"
            + "|blu-?ray|bd-?rip|br-?rip|bdremux|remux|web-?dl|web-?rip|webrip|hdtv|hd-?rip|dvd-?rip|dvd|satrip|tvrip"
            + "|x26[45]|h\\.?26[45]|hevc|avc|xvid|divx|aac\\d?|ac3|dts|dd5|ddp?\\d|10bit|amzn|nf|proper|repack"
            + "|internal|rus|eng|cze?|multi|sub|subs|dubbed)(?![\\p{L}\\p{N}])");

    private EpisodeReading() {
    }

    /**
     * Where the name may say the file stands, most likely first.
     *
     * @param folderSeason the season of the folder it is in, if the folder names one
     */
    static List<EpisodeOrder.Position> positions(String fileName, Optional<Integer> folderSeason) {
        Set<EpisodeOrder.Position> found = new LinkedHashSet<>();
        Optional<EpisodeTags.SeasonEpisode> tag = EpisodeTags.parse(fileName);
        tag.ifPresent(full -> found.add(new EpisodeOrder.Position(full.season(), full.episode())));
        folderSeason.ifPresent(season -> withinSeason(fileName, season).ifPresent(found::add));
        EpisodeOrder.position(fileName).ifPresent(position -> {
            // A name that gives no season is in the folder's, and only there:
            // the first season's episode of that number is another one.
            if (tag.isEmpty() && position.season() == 1 && folderSeason.isPresent()) {
                found.add(new EpisodeOrder.Position(folderSeason.get(), position.episode()));
            } else {
                found.add(position);
            }
        });
        return new ArrayList<>(found);
    }

    /** "1413", "14 13", "S14 13" or "S14.13" in season 14: its 13th episode. */
    static Optional<EpisodeOrder.Position> withinSeason(String fileName, int season) {
        Pattern compact = Pattern.compile("(?i)(?<![\\p{L}\\d])s?0?" + season + "(?:[\\s._]|e)?(\\d{2})(?![\\dpPiI])"
                + "|(?<!\\d)0?" + season + "(\\d{2})(?![\\dpPiI])");
        Matcher matcher = compact.matcher(fileName);
        while (matcher.find()) {
            int episode = Integer.parseInt(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
            if (episode > 0) {
                return Optional.of(new EpisodeOrder.Position(season, episode));
            }
        }
        return Optional.empty();
    }

    /**
     * The numbers that may count episodes from the series' first, in the order
     * the name gives them; none where the name carries a full tag, which says
     * where it stands, whether the guide knows that place or not.
     */
    static List<Integer> runningNumbers(String fileName) {
        List<Integer> numbers = new ArrayList<>();
        if (EpisodeTags.parse(fileName).isPresent()) {
            return numbers;
        }
        Matcher matcher = STANDALONE_NUMBER.matcher(fileName);
        while (matcher.find()) {
            int number = Integer.parseInt(matcher.group(1));
            if (number > 0 && !numbers.contains(number)) {
                numbers.add(number);
            }
        }
        return numbers;
    }

    /**
     * What is left of a tidied name once the release's noise is cut off, if a
     * word worth reading is: "Love Octagon" stays, "720p bluray x264-sujaidr"
     * goes.
     */
    static Optional<String> meaningful(String title) {
        Matcher noise = NOISE.matcher(title);
        String kept = noise.find() ? title.substring(0, noise.start()) : title;
        kept = kept.replaceAll("[\\s._\\-·(\\[]+$", "").strip();
        boolean hasWord = kept.codePoints().filter(Character::isLetter).count() >= 2
                && !kept.toLowerCase(Locale.ROOT).matches("s\\d+e\\d+.*");
        return hasWord ? Optional.of(kept) : Optional.empty();
    }
}

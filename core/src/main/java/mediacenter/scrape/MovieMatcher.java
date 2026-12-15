package mediacenter.scrape;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import mediacenter.media.VideoFiles;

/**
 * Decides which of TheTVDB's movie candidates — if any — is the film on disk.
 *
 * <p>A film offers less to check than a series: there is no season shape, so
 * the case rests on the title, the year, and — where libVLC could read the
 * file — the running time. The year weighs more here than in
 * {@link SeriesMatcher}: it is the only thing that tells <em>Dune</em> (2021)
 * from <em>Dune</em> (1984). The running time is the quieter witness — no
 * ripper's naming can garble it — and it is judged leniently, because cuts
 * and credits legitimately move it. The ambiguity rule bites hardest of all:
 * a folder named after a much-remade film, carrying no year anywhere, is left
 * unidentified on purpose.
 *
 * <p>Pure and static like its sibling, and it borrows the sibling's
 * normalisation and similarity so the two judges read titles the same way.
 */
public final class MovieMatcher {

    /** Below this the names simply are not the same title, whatever else agrees. */
    static final double MINIMUM_TITLE_SCORE = 0.65;

    /** The score a match must reach — higher than the series bar, having fewer signals. */
    static final double MINIMUM_SCORE = 0.75;

    /** How clearly the winner must beat the runner-up; ties are remakes. */
    static final double MINIMUM_LEAD = 0.05;

    /** What agreeing — or disagreeing — on the year is worth. */
    static final double YEAR_WEIGHT = 0.15;

    /**
     * How far a candidate's year may be from the year the file's own name
     * gives before it cannot be that film: a rip of a 1981 film is not a 2025
     * film of the same name, however well the names agree.
     */
    static final int YEARS_APART_AT_MOST = 2;

    /**
     * What a title earns when our name is the whole start of it ("Место
     * встречи" for "Место встречи изменить нельзя"): enough to be weighed,
     * not enough to win alone. Only a running time that fits lifts it past
     * {@link #MINIMUM_SCORE}.
     */
    static final double SHORTENED_TITLE_SCORE = 0.7;

    /** What the running time is worth: a witness, not the verdict. */
    static final double RUNTIME_WEIGHT = 0.1;

    private MovieMatcher() {
    }

    /** One candidate together with the official runtime TheTVDB has for it. */
    public record Candidate(TitleCandidate movie, Optional<Integer> runtimeMinutes) {
    }

    /**
     * The one candidate worth writing to disk, or empty when none is, or when
     * two are too close to call.
     */
    public static Optional<TitleCandidate> pick(
            MovieEvidence evidence, Optional<TitleGuess> guess, List<Candidate> candidates) {

        TitleCandidate best = null;
        double bestScore = 0;
        double secondScore = 0;
        for (Candidate candidate : candidates) {
            double candidateScore = score(evidence, guess, candidate);
            if (candidateScore > bestScore) {
                secondScore = bestScore;
                bestScore = candidateScore;
                best = candidate.movie();
            } else if (candidateScore > secondScore) {
                secondScore = candidateScore;
            }
        }
        if (best == null || bestScore < MINIMUM_SCORE || bestScore - secondScore < MINIMUM_LEAD) {
            return Optional.empty();
        }
        return Optional.of(best);
    }

    /**
     * The candidate's score: the best the title manages against name and
     * aliases, moved by the year and the running time where both sides know
     * one. Not clamped — the number only ranks candidates and clears
     * thresholds, and clamping would flatten the very lead that tells a
     * remake's two years apart.
     */
    static double score(MovieEvidence evidence, Optional<TitleGuess> guess, Candidate candidate) {
        double title = titleScore(evidence, guess, candidate.movie());
        if (title < MINIMUM_TITLE_SCORE) {
            return 0;
        }
        if (!yearFits(evidence, candidate.movie())) {
            return 0;
        }
        // Nor is a 93-minute film the six hours of a miniseries cut into parts.
        if (evidence.duration().isPresent() && candidate.runtimeMinutes().isPresent()
                && !runtimeFits(evidence.duration().get().toMinutes(), candidate.runtimeMinutes().get())) {
            return 0;
        }
        double score = title;
        Optional<Integer> known = evidence.yearHint().or(() -> guess.flatMap(TitleGuess::year));
        if (known.isPresent() && candidate.movie().year().isPresent()) {
            // Off by one is forgiven: festival premiere and wide release
            // straddle new year often enough that the sources disagree.
            score += Math.abs(known.get() - candidate.movie().year().get()) <= 1
                    ? YEAR_WEIGHT
                    : -YEAR_WEIGHT;
        }
        if (evidence.duration().isPresent() && candidate.runtimeMinutes().isPresent()) {
            score += RUNTIME_WEIGHT * runtimeVerdict(
                    evidence.duration().get().toMinutes(), candidate.runtimeMinutes().get());
        }
        return score;
    }

    /** Whether a file of this length could be a film of that runtime at all: within half to double. */
    static boolean runtimeFits(long fileMinutes, int officialMinutes) {
        return officialMinutes <= 0 || (fileMinutes * 2 >= officialMinutes && fileMinutes <= officialMinutes * 2L);
    }

    /** Whether the film could be the one the file's name dates, or the name gives no year to go by. */
    static boolean yearFits(MovieEvidence evidence, TitleCandidate movie) {
        Optional<Integer> named = evidence.yearHint();
        return named.isEmpty() || movie.year().isEmpty()
                || Math.abs(named.get() - movie.year().get()) <= YEARS_APART_AT_MOST;
    }

    /**
     * What the running time says: {@code +1} when the file fits the official
     * runtime, {@code -1} when it cannot be the same film, {@code 0} in the
     * middle ground where a director's cut or an extended edition lives.
     * Lenient on purpose — runtimes honestly disagree by cuts, credits and
     * PAL speed-up, and this witness must never overrule an exact title, only
     * separate two candidates the title cannot.
     */
    static int runtimeVerdict(long fileMinutes, int officialMinutes) {
        long difference = Math.abs(fileMinutes - officialMinutes);
        if (difference <= Math.max(10, Math.round(officialMinutes * 0.15))) {
            return 1;
        }
        if (difference > Math.round(officialMinutes * 0.4)) {
            return -1;
        }
        return 0;
    }

    /** The best similarity any of the candidate's names manages against any of ours. */
    static double titleScore(MovieEvidence evidence, Optional<TitleGuess> guess, TitleCandidate candidate) {
        // The extension is the one part of the file name that is certainly
        // not title; the rest the normalisation and edit distance absorb.
        String fileBaseName = VideoFiles.withoutExtension(evidence.videoFileName());
        double best = 0;
        for (String candidateName : namesOf(candidate)) {
            best = Math.max(best, SeriesMatcher.similarity(candidateName, evidence.folderName()));
            best = Math.max(best, SeriesMatcher.similarity(candidateName, fileBaseName));
            if (startsWithWhole(candidateName, evidence.folderName())) {
                best = Math.max(best, SHORTENED_TITLE_SCORE);
            }
            if (guess.isPresent()) {
                best = Math.max(best, SeriesMatcher.similarity(candidateName, guess.get().title()));
                if (startsWithWhole(candidateName, guess.get().title())) {
                    best = Math.max(best, SHORTENED_TITLE_SCORE);
                }
            }
        }
        return best;
    }

    /** Whether the title begins with every word of the short name, and the short name has two words or more. */
    static boolean startsWithWhole(String title, String shortName) {
        String full = SeriesMatcher.normalize(title);
        String start = SeriesMatcher.normalize(shortName);
        return start.indexOf(' ') > 0 && full.startsWith(start + " ");
    }

    private static List<String> namesOf(TitleCandidate candidate) {
        List<String> names = new ArrayList<>();
        names.add(candidate.name());
        names.addAll(candidate.aliases());
        return names;
    }
}

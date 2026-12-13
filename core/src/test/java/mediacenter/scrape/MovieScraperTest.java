package mediacenter.scrape;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MovieScraperTest {

    private static TitleCandidate movie(long id, String name, int year) {
        return new TitleCandidate(id, name, List.of(), Optional.of(year), Optional.empty(), Optional.empty(),
                Optional.empty());
    }

    /** TMDB as it answers for the Shrek films: the first film always among the results. */
    private static final MetadataProvider TMDB = new MetadataProvider() {
        @Override
        public String name() {
            return "TMDB";
        }

        @Override
        public List<TitleCandidate> searchSeries(String query) {
            return List.of();
        }

        @Override
        public List<TitleCandidate> searchMovies(String query) {
            return query.toLowerCase().contains("halls")
                    ? List.of(movie(13190, "Shrek the Halls", 2007), movie(808, "Shrek", 2001))
                    : List.of(movie(808, "Shrek", 2001), movie(809, "Shrek 2", 2004));
        }

        @Override
        public Optional<Map<Integer, Integer>> episodesPerSeason(long seriesId) {
            return Optional.empty();
        }

        @Override
        public Optional<Integer> movieRuntimeMinutes(long movieId) {
            return Optional.empty();
        }
    };

    @Test
    @DisplayName("in a folder shared by several films, each is judged by its own name, not the folder's")
    void theBoxTitleDoesNotVouchForAFilm(@TempDir Path temp) throws IOException {
        Path shrek = Files.createDirectories(temp.resolve("Shrek"));
        Files.write(shrek.resolve("Shrek the Halls.mp4"), new byte[1]);
        Files.write(shrek.resolve("Shrek 2.mp4"), new byte[1]);
        ScrapedMetadataStore store = ScrapedMetadataStore.movies(ScrapeLocations.inFolder(temp.resolve("state")));
        MovieScraper scraper = new MovieScraper(new MovieEvidenceCollector(MediaDurationProbe.none()),
                Optional.empty(), TMDB, store, new PosterDownloader(ScrapeLocations.inFolder(temp.resolve("state"))));

        scraper.scrape(shrek);

        assertEquals(Optional.of("Shrek the Halls"),
                store.loadForVideo(shrek.resolve("Shrek the Halls.mp4")).map(ScrapedMetadata::title));
        assertEquals(Optional.of("Shrek 2"), store.loadForVideo(shrek.resolve("Shrek 2.mp4")).map(ScrapedMetadata::title));
    }

    @Test
    @DisplayName("a collection's loose film is judged by its own name, and kept for the file, not the folder")
    void aCollectionIsNotItsLooseFilm(@TempDir Path temp) throws IOException {
        Path shrek = Files.createDirectories(temp.resolve("Shrek"));
        Path second = Files.createDirectories(shrek.resolve("Shrek 2 (2004)"));
        Files.write(second.resolve("Shrek.2.2004.720p.BluRay.x264.YIFY.mp4"), new byte[1]);
        Files.write(shrek.resolve("Shrek the Halls.mp4"), new byte[1]);
        ScrapedMetadataStore store = ScrapedMetadataStore.movies(ScrapeLocations.inFolder(temp.resolve("state")));
        MovieScraper scraper = new MovieScraper(new MovieEvidenceCollector(MediaDurationProbe.none()),
                Optional.empty(), TMDB, store, new PosterDownloader(ScrapeLocations.inFolder(temp.resolve("state"))));

        scraper.scrape(shrek);

        assertEquals(Optional.of("Shrek the Halls"),
                store.loadForVideo(shrek.resolve("Shrek the Halls.mp4")).map(ScrapedMetadata::title));
        assertEquals(Optional.empty(), store.load(shrek), "the collection is not that film");
    }

    @Test
    @DisplayName("a film's folder with extras beside the film is still the film's folder")
    void companionsDoNotMakeACollection(@TempDir Path temp) throws IOException {
        Path film = Files.createDirectories(temp.resolve("Shrek 2 (2004)"));
        Files.createDirectories(film.resolve("Other"));
        Files.write(film.resolve("Other").resolve("WWW.YIFY-TORRENTS.COM.jpg"), new byte[1]);
        Files.write(film.resolve("Shrek.2.2004.720p.BluRay.x264.YIFY.mp4"), new byte[1]);
        ScrapedMetadataStore store = ScrapedMetadataStore.movies(ScrapeLocations.inFolder(temp.resolve("state")));
        MovieScraper scraper = new MovieScraper(new MovieEvidenceCollector(MediaDurationProbe.none()),
                Optional.empty(), TMDB, store, new PosterDownloader(ScrapeLocations.inFolder(temp.resolve("state"))));

        scraper.scrape(film);

        assertEquals(Optional.of("Shrek 2"), store.load(film).map(ScrapedMetadata::title));
    }

    @Test
    @DisplayName("a cartoon and a live-action film of one name: the look at the file decides")
    void theLookDecidesBetweenKinds(@TempDir Path temp) throws IOException {
        Path folder = Files.createDirectories(temp.resolve("Herkules"));
        Files.write(folder.resolve("Herkules DVDRip.CZ-Wardog.mp4"), new byte[1]);
        MetadataProvider herculeses = new MetadataProvider() {
            @Override public String name() { return "TMDB"; }
            @Override public List<TitleCandidate> searchSeries(String query) { return List.of(); }
            @Override public List<TitleCandidate> searchMovies(String query) {
                return List.of(
                        new TitleCandidate(184315, "Hercules", List.of(), Optional.of(2014), Optional.empty(),
                                Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(false)),
                        new TitleCandidate(11970, "Hercules", List.of(), Optional.of(1997), Optional.empty(),
                                Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(true)));
            }
            @Override public Optional<Map<Integer, Integer>> episodesPerSeason(long id) { return Optional.empty(); }
            @Override public Optional<Integer> movieRuntimeMinutes(long id) { return Optional.empty(); }
        };
        ScrapedMetadataStore store = ScrapedMetadataStore.movies(ScrapeLocations.inFolder(temp.resolve("state")));
        MovieScraper scraper = new MovieScraper(new MovieEvidenceCollector(MediaDurationProbe.none()),
                Optional.empty(), herculeses, store, new PosterDownloader(ScrapeLocations.inFolder(temp.resolve("state"))),
                Optional.empty(), Optional.of(video -> Optional.of(true)));

        scraper.scrape(folder);

        assertEquals(Optional.of(11970L), store.load(folder).map(ScrapedMetadata::providerId));
    }
}

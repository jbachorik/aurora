package mediacenter.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import mediacenter.ingest.CategoryAdvisor.Advice;
import mediacenter.ingest.DestinationRouter.Destination;
import mediacenter.ingest.LibraryTree.Category;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Where files go, decided against a made-up library tree. */
class DestinationRouterTest {

    @TempDir
    Path temp;

    private IngestFixture fixture;
    private LibraryTree tree;
    /** What the pretend model was asked, in order. */
    private final List<List<String>> asked = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        fixture = new IngestFixture(temp);
        tree = LibraryTree.read(fixture.settings);
    }

    private DestinationRouter routerAdvising(String category, double confidence) {
        CategoryAdvisor advisor = (identification, fileName, categories) -> {
            asked.add(categories);
            return Optional.of(new Advice(category, confidence));
        };
        return new DestinationRouter(fixture.settings, tree, Optional.of(advisor));
    }

    private static Identification named(String fileName) {
        return Identifier.fromName(fileName, Optional.empty());
    }

    private Destination route(DestinationRouter router, String fileName) {
        return router.route(named(fileName), fileName);
    }

    @Test
    void theTreeIsReadAsSeriesShelvesAndCategories() {
        List<String> series = tree.seriesFolders().stream().map(LibraryTree.SeriesFolder::name).toList();
        List<String> categories = tree.categories().stream().map(Category::label).toList();

        assertEquals(List.of("Aardvark Lane 2", "Orbit Street", "The Lamplighters", "Flatmates", "Medics 4077"), series);
        assertEquals(List.of("Series", "Series/Animation", "Movies", "Movies/Action", "Movies/Animated",
                "Movies/Comedy"), categories);
    }

    @Test
    void anEpisodeOfAShelvedSeriesGoesToItsSeasonWithoutAskingAnyone() {
        Destination destination = route(routerAdvising("Movies/Comedy", 1), "the.lamplighters.s01e03.720p.x264.mkv");

        assertEquals(fixture.library.resolve("Series/Animation/The Lamplighters/Season 01")
                .resolve("the.lamplighters.s01e03.720p.x264.mp4"), destination.file());
        assertFalse(destination.inbox());
        assertTrue(asked.isEmpty(), "an existing series folder needs no model");
    }

    @Test
    void aNewSeasonIsNamedLikeItsSiblings() {
        DestinationRouter router = routerAdvising("unused", 0);

        assertEquals(fixture.library.resolve("Series/Flatmates/Season 7/Flatmates.S07E01.mp4"),
                route(router, "Flatmates.S07E01.avi").file());
        assertEquals(fixture.library.resolve("Series/Medics 4077/05/Medics.4077.S05E02.mp4"),
                route(router, "Medics.4077.S05E02.avi").file());
        assertEquals(fixture.library.resolve("Series/Animation/The Lamplighters/Season 12/Lamplighters 12x04.mp4"),
                route(router, "Lamplighters 12x04.avi").file());
    }

    @Test
    void aSeriesKeptFlatStaysFlat() {
        Destination destination = route(routerAdvising("unused", 0), "Aardvark.Lane.2.S02E05.avi");

        assertEquals(fixture.library.resolve("Series/Aardvark Lane 2/Aardvark.Lane.2.S02E05.mp4"),
                destination.file());
    }

    @Test
    void aFilmGoesWhereTheModelIsSureItBelongs() {
        Destination destination = route(routerAdvising("Movies/Comedy", 0.9), "Ace.Ventura.1994.1080p.BluRay.mkv");

        assertEquals(fixture.library.resolve("Movies/Comedy/Ace.Ventura.1994.1080p.BluRay.mp4"), destination.file());
        assertEquals(List.of(List.of("Movies", "Movies/Action", "Movies/Animated", "Movies/Comedy")), asked,
                "a film is offered the film categories only");
    }

    @Test
    void belowTheThresholdAFilmGoesToTheInbox() {
        Destination destination = route(routerAdvising("Movies/Comedy", 0.5), "Some.Film.2019.mkv");

        assertEquals(fixture.library.resolve("_inbox/Some.Film.2019.mp4"), destination.file());
        assertTrue(destination.inbox());
    }

    @Test
    void withoutAModelEverythingNewGoesToTheInbox() {
        DestinationRouter router = new DestinationRouter(fixture.settings, tree, Optional.empty());

        assertTrue(route(router, "Some.Film.2019.mkv").inbox());
        assertTrue(route(router, "Brand.New.Show.S01E01.mkv").inbox());
    }

    @Test
    void adviceNeverLeadsIntoPersonalRecordingsOrOutOfTheLibrary() {
        assertTrue(route(routerAdvising("camera", 1), "Holiday.2024.mkv").inbox());
        assertTrue(route(routerAdvising("camera/2024", 1), "Holiday.2024.mkv").inbox());
        assertTrue(route(routerAdvising("Movies/../../elsewhere", 1), "Holiday.2024.mkv").inbox());
        assertTrue(route(routerAdvising("Movies/_originals", 1), "Holiday.2024.mkv").inbox());
        assertTrue(route(routerAdvising("Series/Animation", 1), "Holiday.2024.mkv").inbox(),
                "a film is not filed among the series");
    }

    @Test
    void aProposedNewCategoryIsMadeBesideTheExistingOnes() {
        Destination destination = route(routerAdvising("Movies/Horror", 0.8), "Alien.1979.mkv");

        assertEquals(fixture.library.resolve("Movies/Horror/Alien.1979.mp4"), destination.file());
    }

    @Test
    void aSeriesNewToTheLibraryGetsItsOwnFolderInTheChosenCategory() {
        Destination destination = route(routerAdvising("Series/Animation", 0.85), "Gus.and.Pip.S03E02.mkv");

        assertEquals(fixture.library.resolve(
                "Series/Animation/Gus and Pip/Season 03/Gus.and.Pip.S03E02.mp4"), destination.file());
    }

    @Test
    void namesAreReadIntoTitlesYearsAndEpisodes() {
        Identification episode = Identifier.fromName("S02E05.mkv", Optional.of("The.Lamplighters.S02.720p.WEB"));
        assertEquals(Identification.Kind.SERIES, episode.kind());
        assertEquals("The Lamplighters", episode.title());
        assertEquals(5, episode.episode().orElseThrow().episode());

        Identification film = named("Lock,.Stock.and.Two.Smoking.Barrels.1998.1080p.BluRay.x264.YIFY.mp4");
        assertEquals(Identification.Kind.MOVIE, film.kind());
        assertEquals("Lock, Stock and Two Smoking Barrels", film.title());
        assertEquals(Optional.of(1998), film.year());

        assertEquals("BlowDry", named("BlowDry.avi").title());
        assertEquals("Chappie", named("Chappie.HDRip.XViD-ETRG.avi").title());
    }
}

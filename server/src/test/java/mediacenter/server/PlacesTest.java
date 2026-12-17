package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import mediacenter.media.ExifFacts.Position;

class PlacesTest {

    /** Lines in GeoNames' own shape: id, name, ascii name, other names, latitude, longitude, class, code, country. */
    private static final String LIST = String.join("\n",
            "2990440\tNice\tNice\t\t43.70313\t7.26608\tP\tPPLA2\tFR\t\t93\t06\t061\t06088\t342669",
            "3038266\tAntibes\tAntibes\t\t43.58127\t7.12487\tP\tPPL\tFR\t\t93\t06\t061\t06004\t72999",
            "6618607\tVieux Nice\tVieux Nice\t\t43.6975\t7.2756\tP\tPPLX\tFR\t\t93\t06\t061\t06088\t0",
            "2993458\tMonaco\tMonaco\t\t43.73333\t7.41667\tP\tPPLC\tMC\t\t00\t\t\t\t32965",
            "3451190\tRio de Janeiro\tRio de Janeiro\t\t-22.90642\t-43.18223\tP\tPPLA\tBR\t\t21\t\t\t\t6747815",
            "4706736\tTaipei-ish\tbroken\t\tnot a number\t1\tP\tPPL\tTW",
            "");

    private static Places.Towns towns() throws IOException {
        return Places.Towns.read(new ByteArrayInputStream(LIST.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("a position is named after the nearest town and its country, parts of cities left out")
    void nearest() throws IOException {
        Places places = new Places(towns());
        assertEquals(Optional.of("Nice, France"), places.name(new Position(43.6961, 7.2718)));
        assertEquals(Optional.of("Antibes, France"), places.name(new Position(43.57, 7.11)));
        assertEquals(Optional.of("Monaco, Monaco"), places.name(new Position(43.7384, 7.4246)));
        assertEquals(Optional.of("Rio de Janeiro, Brazil"), places.name(new Position(-22.95, -43.21)));
        assertEquals(4, towns().size(), "the broken line and the part of a city are not read");
    }

    @Test
    @DisplayName("a town is found by its name in its country, without accents, case or punctuation")
    void townByName() throws IOException {
        Places places = new Places(towns());
        assertTrue(places.ready());
        assertEquals(Optional.of("Rio de Janeiro"), places.town("rio-de-janeiro", "BR"));
        assertEquals(Optional.of("Nice"), places.town("NICE", "fr"));
        assertEquals(Optional.of("Antibes"), places.town("Antíbes", "FR"));
        assertEquals(Optional.empty(), places.town("Nice", "BR"), "not a town in that country");
        assertEquals(Optional.empty(), places.town("Vieux Nice", "FR"), "parts of cities are not read");
        assertEquals(Optional.empty(), places.town("", "FR"));
    }

    @Test
    @DisplayName("far from any town only the country is named, and nothing far out at sea")
    void far() throws IOException {
        Places places = new Places(towns());
        // About 60 km south of Nice, at sea but within the country's reach.
        assertEquals(Optional.of("France"), places.name(new Position(43.15, 7.26)));
        assertEquals(Optional.empty(), places.name(new Position(40.0, 5.0)));
        assertEquals(Optional.empty(), places.name(new Position(-60, 120)));
    }

    @Test
    @DisplayName("the list is read out of the zip GeoNames serves")
    void zip() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("cities1000.txt"));
            zip.write(LIST.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        assertEquals(4, Places.Towns.readZip(new ByteArrayInputStream(bytes.toByteArray())).size());
    }

    @Test
    @DisplayName("distances are great-circle kilometres")
    void kilometres() {
        assertEquals(17.8, Places.kilometres(43.70313, 7.26608, 43.58127, 7.12487), 0.5);
    }
}

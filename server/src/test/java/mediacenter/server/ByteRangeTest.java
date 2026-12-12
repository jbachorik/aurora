package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import mediacenter.server.ByteRange.Request;

class ByteRangeTest {

    private static final long SIZE = 1000;

    @Test
    void aClosedRangeIsTakenAsWritten() {
        assertEquals(part(100, 199), ByteRange.parse("bytes=100-199", SIZE));
        assertEquals(100, new ByteRange(100, 199).length());
        assertEquals(part(0, 0), ByteRange.parse("bytes=0-0", SIZE));
    }

    @Test
    void anOpenRangeRunsToTheEnd() {
        assertEquals(part(100, 999), ByteRange.parse("bytes=100-", SIZE));
        assertEquals(part(0, 999), ByteRange.parse("Bytes = 0-".replace(" ", ""), SIZE));
    }

    @Test
    void aSuffixRangeCountsFromTheEnd() {
        assertEquals(part(500, 999), ByteRange.parse("bytes=-500", SIZE));
        // More than there is: the whole file, as a part.
        assertEquals(part(0, 999), ByteRange.parse("bytes=-5000", SIZE));
    }

    @Test
    @DisplayName("an end past the file is clipped; a start past it cannot be satisfied")
    void rangesAreHeldToTheFile() {
        assertEquals(part(900, 999), ByteRange.parse("bytes=900-5000", SIZE));
        assertInstanceOf(Request.Unsatisfiable.class, ByteRange.parse("bytes=1000-", SIZE));
        assertInstanceOf(Request.Unsatisfiable.class, ByteRange.parse("bytes=5000-6000", SIZE));
        assertInstanceOf(Request.Unsatisfiable.class, ByteRange.parse("bytes=-0", SIZE));
        assertInstanceOf(Request.Unsatisfiable.class, ByteRange.parse("bytes=0-", 0));
    }

    @Test
    @DisplayName("anything that is not one plain byte range means the whole file")
    void everythingElseIsNoRange() {
        assertInstanceOf(Request.Whole.class, ByteRange.parse(null, SIZE));
        assertInstanceOf(Request.Whole.class, ByteRange.parse("", SIZE));
        assertInstanceOf(Request.Whole.class, ByteRange.parse("items=0-5", SIZE));
        assertInstanceOf(Request.Whole.class, ByteRange.parse("bytes=0-99,200-299", SIZE));
        assertInstanceOf(Request.Whole.class, ByteRange.parse("bytes=abc-def", SIZE));
        assertInstanceOf(Request.Whole.class, ByteRange.parse("bytes=200-100", SIZE));
        assertInstanceOf(Request.Whole.class, ByteRange.parse("bytes=-", SIZE));
        assertInstanceOf(Request.Whole.class, ByteRange.parse("bytes=5", SIZE));
    }

    private static Request part(long start, long end) {
        return new Request.Part(new ByteRange(start, end));
    }
}

package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class VttShiftTest {

    @Test
    void timesCountFromTheMomentAndWhatIsOverGoes() {
        String shifted = VttShift.from("WEBVTT\r\n\r\n1\r\n00:01.000 --> 00:04.000\r\nOver\r\n\r\n"
                + "2\r\n00:09.000 --> 00:12.500 line:80%\r\nUnder way\r\n\r\n"
                + "01:00:11.000 --> 01:00:12.000\r\nLater\r\n", 10);

        assertEquals("WEBVTT\n\n2\n00:00:00.000 --> 00:00:02.500 line:80%\nUnder way\n\n"
                + "01:00:01.000 --> 01:00:02.000\nLater\n\n", shifted);
    }
}

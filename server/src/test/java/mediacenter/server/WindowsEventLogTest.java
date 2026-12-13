package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class WindowsEventLogTest {

    @Test
    @DisplayName("an event is one line without double quotes, cut short when long")
    void plain() {
        assertEquals("Could not read 'x' | at line 2", WindowsEventLog.plain("Could not read \"x\"\n   at line 2  "));
        String cut = WindowsEventLog.plain("a".repeat(WindowsEventLog.MOST_CHARACTERS + 50));
        assertEquals(WindowsEventLog.MOST_CHARACTERS, cut.length());
        assertTrue(cut.endsWith("…"));
    }
}

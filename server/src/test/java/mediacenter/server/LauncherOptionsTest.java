package mediacenter.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;

import org.junit.jupiter.api.Test;

class LauncherOptionsTest {

    @Test
    void readsOnlyTheSystemPropertiesOutOfLauncherOptions() {
        assertEquals(
                Map.of("jdk.net.unixdomain.tmpdir", "C:\\Temp\\jdk-uds", "spaced", "a b", "flag", ""),
                LauncherOptions.systemProperties(
                        "-Xmx1g  -Djdk.net.unixdomain.tmpdir=C:\\Temp\\jdk-uds --enable-preview "
                                + "-Dspaced=\"a b\" -Dflag -D -D=x"));
    }

    @Test
    void doesNothingOnTheJvm() {
        // The tests run on the JVM, where the launcher has already applied the variable.
        String before = System.getProperty("jdk.net.unixdomain.tmpdir");
        LauncherOptions.applyWhenNative();
        assertEquals(before, System.getProperty("jdk.net.unixdomain.tmpdir"));
    }
}

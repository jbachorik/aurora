package mediacenter.logging;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LoggingTest {

    @Test
    @DisplayName("the log file is UTF-8, so names in any script read back as written")
    void writesUtf8(@TempDir Path directory) throws Exception {
        Logger root = Logger.getLogger("");
        List<Handler> before = List.of(root.getHandlers());
        Level level = root.getLevel();
        try {
            Logging.configure(directory, "test.log");
            Logger.getLogger("LoggingTest").info("Identified \"Старая крепость на реке\"");
            for (Handler handler : root.getHandlers()) {
                handler.flush();
            }
            String written;
            try (var files = Files.list(directory)) {
                Path file = files.filter(path -> path.getFileName().toString().startsWith("test.log"))
                        .filter(path -> !path.toString().endsWith(".lck")).findFirst().orElseThrow();
                written = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            }
            assertTrue(written.contains("Старая крепость на реке"), written);
        } finally {
            for (Handler handler : root.getHandlers()) {
                root.removeHandler(handler);
                handler.close();
            }
            before.forEach(root::addHandler);
            root.setLevel(level);
        }
    }
}

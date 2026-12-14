package mediacenter.config;

import java.nio.file.Path;
import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * Where a head keeps its files when nobody said otherwise.
 *
 * <p>The same per-platform directory the JavaFX application uses, so that on a
 * machine running more than one head they find each other's watched marks and
 * history without being pointed at them:
 *
 * <ul>
 *   <li>Windows — {@code %APPDATA%\SimpleMediaCenter}</li>
 *   <li>macOS — {@code ~/Library/Application Support/SimpleMediaCenter}</li>
 *   <li>anything else — {@code $XDG_CONFIG_HOME/SimpleMediaCenter}, falling
 *       back to {@code ~/.config}</li>
 * </ul>
 *
 * <p>Nothing is created here; whoever writes the first file creates the
 * directory.
 */
public final class DataDirectories {

    public static final String APPLICATION_DIRECTORY_NAME = "SimpleMediaCenter";

    private DataDirectories() {
    }

    /** The data directory for the machine this is running on. */
    public static Path defaultDirectory() {
        return resolve(System.getProperty("os.name", ""), System::getenv, System.getProperty("user.home", "."));
    }

    /** The same decision with the environment handed in, so it can be tested anywhere. */
    static Path resolve(String osName, UnaryOperator<String> environment, String userHome) {
        String os = osName.toLowerCase(Locale.ROOT);
        Path base;
        if (os.contains("win")) {
            String appData = environment.apply("APPDATA");
            base = isBlank(appData) ? Path.of(userHome, "AppData", "Roaming") : Path.of(appData);
        } else if (os.contains("mac")) {
            base = Path.of(userHome, "Library", "Application Support");
        } else {
            String configHome = environment.apply("XDG_CONFIG_HOME");
            base = isBlank(configHome) ? Path.of(userHome, ".config") : Path.of(configHome);
        }
        return base.resolve(APPLICATION_DIRECTORY_NAME);
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }
}

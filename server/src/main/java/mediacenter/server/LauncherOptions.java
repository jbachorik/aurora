package mediacenter.server;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The system properties the {@code java} launcher would have taken from
 * {@code JDK_JAVA_OPTIONS}, for the server built as a native executable.
 *
 * <p>A native executable has no launcher, so that variable is ignored — and a
 * machine may depend on it: on one where Unix-domain sockets cannot be made in
 * the temporary folder, {@code -Djdk.net.unixdomain.tmpdir=...} there is what
 * lets the HTTP server open its selector at all. Only {@code -D} settings are
 * carried over, and none that the command line already set.
 */
final class LauncherOptions {

    /** Set by GraalVM in a native executable at run time. */
    private static final String IMAGE_CODE = "org.graalvm.nativeimage.imagecode";

    private LauncherOptions() {
    }

    /** Applies the variable's {@code -D} settings when running as a native executable; otherwise does nothing. */
    static void applyWhenNative() {
        if (!"runtime".equals(System.getProperty(IMAGE_CODE))) {
            return;
        }
        Optional.ofNullable(System.getenv("JDK_JAVA_OPTIONS"))
                .map(LauncherOptions::systemProperties)
                .orElse(Map.of())
                .forEach((key, value) -> {
                    if (System.getProperty(key) == null) {
                        System.setProperty(key, value);
                    }
                });
    }

    /**
     * The {@code -Dkey=value} settings in a launcher option string, split at
     * white space as the launcher splits it, with double quotes grouping.
     */
    static Map<String, String> systemProperties(String options) {
        Map<String, String> properties = new LinkedHashMap<>();
        StringBuilder word = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i <= options.length(); i++) {
            char c = i < options.length() ? options.charAt(i) : ' ';
            if (c == '"') {
                quoted = !quoted;
            } else if (Character.isWhitespace(c) && !quoted) {
                addProperty(word.toString(), properties);
                word.setLength(0);
            } else {
                word.append(c);
            }
        }
        return properties;
    }

    private static void addProperty(String option, Map<String, String> properties) {
        if (!option.startsWith("-D") || option.length() <= 2) {
            return;
        }
        int equals = option.indexOf('=');
        if (equals < 0) {
            properties.put(option.substring(2), "");
        } else if (equals > 2) {
            properties.put(option.substring(2, equals), option.substring(equals + 1));
        }
    }
}

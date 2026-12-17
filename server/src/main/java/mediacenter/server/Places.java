package mediacenter.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import mediacenter.media.ExifFacts.Position;

/**
 * Names where a photograph was taken, without asking anyone: the nearest town
 * in GeoNames' list of places of a thousand people or more, downloaded once to
 * the server's disk and held in memory. Its country's English name follows.
 */
final class Places {

    private static final Logger LOG = Logger.getLogger(Places.class.getName());

    /** Nearer than this, the photograph is named after the town. */
    static final double TOWN_KM = 25;

    /** Nearer than this, after its country at least; farther, it was at sea or in the wilds. */
    static final double COUNTRY_KM = 150;

    private static final double EARTH_KM = 6371;

    private final Path folder;
    private final URI download;
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile Towns towns;

    /** @param folder where the list is kept; @param download where it comes from the first time */
    Places(Path folder, URI download) {
        this.folder = folder;
        this.download = download;
    }

    /** For tests: the list already read. */
    Places(Towns towns) {
        this.folder = null;
        this.download = null;
        this.towns = towns;
        started.set(true);
    }

    /**
     * Where the position is, as "town, country" or the country alone; empty
     * where nothing is near, and while the list is still being fetched or read.
     */
    Optional<String> name(Position position) {
        Towns known = towns;
        if (known == null) {
            if (started.compareAndSet(false, true)) {
                Thread.ofVirtual().name("places").start(this::load);
            }
            return Optional.empty();
        }
        return known.name(position);
    }

    /** Whether the list of towns has been read; asking starts reading it. */
    boolean ready() {
        if (towns == null && started.compareAndSet(false, true)) {
            Thread.ofVirtual().name("places").start(this::load);
        }
        return towns != null;
    }

    /**
     * The town of that name in the country, as GeoNames spells it, the name
     * compared without accents, case and punctuation; empty where the list
     * has none, or is not read yet.
     */
    Optional<String> town(String name, String countryCode) {
        Towns known = towns;
        return known == null ? Optional.empty() : known.town(name, countryCode);
    }

    private void load() {
        Path file = folder.resolve(fileName());
        try {
            if (!Files.isRegularFile(file)) {
                LOG.info(() -> "Downloading the list of towns from " + download);
                Files.createDirectories(folder);
                Path partial = folder.resolve(file.getFileName() + ".partial");
                HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
                        .followRedirects(HttpClient.Redirect.NORMAL).build();
                HttpResponse<Path> response = client.send(HttpRequest.newBuilder(download)
                        .timeout(Duration.ofMinutes(10)).GET().build(), HttpResponse.BodyHandlers.ofFile(partial));
                if (response.statusCode() != 200) {
                    Files.deleteIfExists(partial);
                    throw new IOException("HTTP " + response.statusCode());
                }
                Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
            }
            try (InputStream in = Files.newInputStream(file)) {
                towns = file.getFileName().toString().endsWith(".zip") ? Towns.readZip(in) : Towns.read(in);
            }
            LOG.info(() -> "Read " + towns.size() + " towns from " + file);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            started.set(false);
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.WARNING, () -> "Could not get the list of towns from " + download + ": " + e.getMessage());
            // Asked again after a while, not on every photograph.
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(Duration.ofMinutes(15));
                } catch (InterruptedException ignored) {
                    return;
                }
                started.set(false);
            });
        }
    }

    private String fileName() {
        String path = download.getPath();
        String name = path.substring(path.lastIndexOf('/') + 1);
        return name.isBlank() ? "towns.zip" : name;
    }

    static double kilometres(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * EARTH_KM * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** The towns, filed in cells of one degree for finding the nearest quickly. */
    static final class Towns {

        private final List<String> names = new ArrayList<>();
        private final List<String> countries = new ArrayList<>();
        private float[] latitudes = new float[1024];
        private float[] longitudes = new float[1024];
        private final Map<Long, List<Integer>> cells = new HashMap<>();
        private final Map<String, String> countryNames = new HashMap<>();
        private volatile Map<String, String> byName;

        /** GeoNames' tab-separated lines: name in column 2, position in 5 and 6, kind in 8, country in 9. */
        static Towns read(InputStream in) throws IOException {
            Towns towns = new Towns();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] columns = line.split("\t", -1);
                if (columns.length < 9) {
                    continue;
                }
                // Parts of a city (PPLX) would name a photograph after its street corner.
                if (columns[7].equals("PPLX")) {
                    continue;
                }
                try {
                    towns.add(columns[1], columns[8], Double.parseDouble(columns[4]), Double.parseDouble(columns[5]));
                } catch (NumberFormatException ignored) {
                    // A line the list's own format does not hold to.
                }
            }
            return towns;
        }

        /** The list as GeoNames serves it: one text file in a zip. */
        static Towns readZip(InputStream in) throws IOException {
            ZipInputStream zip = new ZipInputStream(in);
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.getName().endsWith(".txt") && !entry.getName().toLowerCase(Locale.ROOT).contains("readme")) {
                    return read(zip);
                }
            }
            throw new IOException("no list of towns in the zip");
        }

        void add(String name, String country, double latitude, double longitude) {
            int index = names.size();
            if (index == latitudes.length) {
                latitudes = Arrays.copyOf(latitudes, index * 2);
                longitudes = Arrays.copyOf(longitudes, index * 2);
            }
            names.add(name);
            countries.add(country.intern());
            latitudes[index] = (float) latitude;
            longitudes[index] = (float) longitude;
            cells.computeIfAbsent(cell((int) Math.floor(latitude), (int) Math.floor(longitude)), key -> new ArrayList<>())
                    .add(index);
        }

        int size() {
            return names.size();
        }

        private static long cell(int latitude, int longitude) {
            int wrapped = Math.floorMod(longitude + 180, 360) - 180;
            return ((long) latitude << 32) | (wrapped & 0xFFFFFFFFL);
        }

        Optional<String> name(Position position) {
            double lat = position.latitude();
            double lon = position.longitude();
            int cellLat = (int) Math.floor(lat);
            int cellLon = (int) Math.floor(lon);
            // A degree of latitude is 111 km; of longitude, less toward the poles.
            int rows = 2;
            int columns = (int) Math.min(180, Math.ceil(2 / Math.max(0.05, Math.cos(Math.toRadians(lat)))));
            int nearest = -1;
            double best = Double.MAX_VALUE;
            for (int dLat = -rows; dLat <= rows; dLat++) {
                for (int dLon = -columns; dLon <= columns; dLon++) {
                    List<Integer> inCell = cells.get(cell(cellLat + dLat, cellLon + dLon));
                    if (inCell == null) {
                        continue;
                    }
                    for (int index : inCell) {
                        double distance = kilometres(lat, lon, latitudes[index], longitudes[index]);
                        if (distance < best) {
                            best = distance;
                            nearest = index;
                        }
                    }
                }
            }
            if (nearest < 0 || best > COUNTRY_KM) {
                return Optional.empty();
            }
            String country = countryName(countries.get(nearest));
            if (best > TOWN_KM) {
                return country.isEmpty() ? Optional.empty() : Optional.of(country);
            }
            return Optional.of(country.isEmpty() ? names.get(nearest) : names.get(nearest) + ", " + country);
        }

        Optional<String> town(String name, String countryCode) {
            Map<String, String> index = byName;
            if (index == null) {
                synchronized (this) {
                    if (byName == null) {
                        Map<String, String> built = new HashMap<>();
                        for (int i = 0; i < names.size(); i++) {
                            built.putIfAbsent(folded(names.get(i)) + "|" + countries.get(i), names.get(i));
                        }
                        byName = built;
                    }
                    index = byName;
                }
            }
            String key = folded(name);
            return key.isEmpty() ? Optional.empty()
                    : Optional.ofNullable(index.get(key + "|" + countryCode.toUpperCase(Locale.ROOT)));
        }

        /** A name without accents, case, spaces and punctuation: "Fažana" and "fazana" alike. */
        static String folded(String name) {
            return java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD)
                    .replaceAll("\\p{M}", "").replaceAll("[^\\p{L}\\p{N}]", "").toLowerCase(Locale.ROOT);
        }

        private String countryName(String code) {
            return countryNames.computeIfAbsent(code, key -> key.isBlank() ? ""
                    : Locale.of("", key).getDisplayCountry(Locale.ENGLISH));
        }
    }
}

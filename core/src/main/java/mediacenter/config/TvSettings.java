package mediacenter.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import mediacenter.json.JsonException;
import mediacenter.json.JsonFiles;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.media.MediaRoot;
import mediacenter.media.MediaRootType;

/**
 * What the headless heads are told: where the library is, and how the
 * television server and the ingest tool should treat it.
 *
 * <p>One file for both, because they describe the same library — the server
 * hides the folders the ingest tool files originals into. Nothing about a
 * particular house is compiled in: every path, port and endpoint comes from
 * this file, and what the file leaves out takes the defaults spelled out here.
 *
 * <p>The file is written by hand or by the server's settings page, which
 * writes every setting out with its value ({@link #toJson()}). A broken file
 * is reported and left exactly where it is rather than moved aside for
 * defaults: a server with no library to show has nothing to fall back to.
 *
 * @param mediaRoots        the folders the server shows, as they are on disk
 * @param hiddenFolderNames folder names never shown, compared without regard
 *                          to case; names starting with an underscore are
 *                          hidden whether listed or not
 * @param stateDirectory    where watched marks, history and caches are kept
 * @param conversion        whether and how the server converts a video the
 *                          television cannot play when it is asked to
 */
public record TvSettings(
        List<MediaRoot> mediaRoots,
        Set<String> hiddenFolderNames,
        Path stateDirectory,
        Server server,
        Ingest ingest,
        Conversion conversion,
        Scraping scraping,
        Photos photos,
        Music music) {

    public static final String FILE_NAME = "tv.json";

    /**
     * Music roots: what is looked up online for them, and the slideshows'
     * music chosen to suit their photographs.
     *
     * @param coverArt       whether a music folder without a picture gets its
     *                       album's cover, or its artist's picture, looked up
     * @param lyrics         whether a track's lyrics are looked up
     * @param coverArtUrl    the music catalogue's API covers come from (Deezer's)
     * @param lyricsUrl      the lyrics service (LRCLIB)
     * @param smartSoundtrack whether a slideshow's music is chosen by Ollama's
     *                       model to suit its photographs, from music it labelled
     * @param artistInfo     whether an artist's folder gets what Wikipedia says
     *                       about the artist looked up, with facts Ollama's model
     *                       picks out of it where it is set up
     * @param artistInfoUrl  the Wikipedia it is looked up in
     * @param slideshowEnergy the liveliest a slideshow's track may be, 1 (very
     *                       quiet) to 5 (loud and fast), as the model labelled it:
     *                       slideshows want soft music in the background
     * @param slideshowSkip  artists and genres never played in a slideshow: a
     *                       name matches a folder of that name in the track's path,
     *                       or a genre its album was labelled with that contains it
     * @param radio          whether a music root starts with Radio: internet
     *                       stations kept, played through the server, and found
     *                       in the station directory
     * @param radioDirectoryUrl the station directory searched (radio-browser's API)
     */
    public record Music(boolean coverArt, boolean lyrics, String coverArtUrl, String lyricsUrl,
            boolean smartSoundtrack, boolean artistInfo, String artistInfoUrl, int slideshowEnergy,
            List<String> slideshowSkip, boolean radio, String radioDirectoryUrl) {

        public static final String DEFAULT_COVER_ART_URL = "https://api.deezer.com";
        public static final String DEFAULT_LYRICS_URL = "https://lrclib.net";
        public static final String DEFAULT_ARTIST_INFO_URL = "https://en.wikipedia.org";
        public static final int DEFAULT_SLIDESHOW_ENERGY = 2;
        public static final List<String> DEFAULT_SLIDESHOW_SKIP = List.of("metal", "punk", "hardcore", "industrial");
        public static final String DEFAULT_RADIO_DIRECTORY_URL = "https://de1.api.radio-browser.info";
        public static final Music DEFAULT = new Music(true, true, DEFAULT_COVER_ART_URL, DEFAULT_LYRICS_URL, true,
                true, DEFAULT_ARTIST_INFO_URL);

        public Music {
            coverArtUrl = coverArtUrl == null || coverArtUrl.isBlank() ? DEFAULT_COVER_ART_URL : coverArtUrl;
            lyricsUrl = lyricsUrl == null || lyricsUrl.isBlank() ? DEFAULT_LYRICS_URL : lyricsUrl;
            artistInfoUrl = artistInfoUrl == null || artistInfoUrl.isBlank() ? DEFAULT_ARTIST_INFO_URL : artistInfoUrl;
            slideshowEnergy = Math.max(1, Math.min(5, slideshowEnergy));
            slideshowSkip = slideshowSkip == null ? DEFAULT_SLIDESHOW_SKIP
                    : slideshowSkip.stream().filter(name -> name != null && !name.isBlank()).map(String::trim).toList();
            radioDirectoryUrl = radioDirectoryUrl == null || radioDirectoryUrl.isBlank() ? DEFAULT_RADIO_DIRECTORY_URL
                    : radioDirectoryUrl;
        }

        public Music(boolean coverArt, boolean lyrics, String coverArtUrl, String lyricsUrl, boolean smartSoundtrack,
                boolean artistInfo, String artistInfoUrl, int slideshowEnergy, List<String> slideshowSkip) {
            this(coverArt, lyrics, coverArtUrl, lyricsUrl, smartSoundtrack, artistInfo, artistInfoUrl, slideshowEnergy,
                    slideshowSkip, true, DEFAULT_RADIO_DIRECTORY_URL);
        }

        public Music(boolean coverArt, boolean lyrics, String coverArtUrl, String lyricsUrl, boolean smartSoundtrack,
                boolean artistInfo, String artistInfoUrl) {
            this(coverArt, lyrics, coverArtUrl, lyricsUrl, smartSoundtrack, artistInfo, artistInfoUrl,
                    DEFAULT_SLIDESHOW_ENERGY, DEFAULT_SLIDESHOW_SKIP);
        }

        public Music(boolean coverArt, boolean lyrics, String coverArtUrl, String lyricsUrl, boolean smartSoundtrack) {
            this(coverArt, lyrics, coverArtUrl, lyricsUrl, smartSoundtrack, true, DEFAULT_ARTIST_INFO_URL);
        }
    }

    /**
     * Photographs: the copies made small enough for the television, and the
     * slideshow's pace.
     *
     * @param cacheDirectory   where the small copies are kept, on the server's
     *                         own disk
     * @param cacheMegabytes   how much room they may take; past it the copies
     *                         looked at longest ago go
     * @param slideshowSeconds how long a slideshow shows each photograph
     * @param describe         whether Ollama's vision model writes a line about
     *                         each photograph shown, where Ollama is set up
     * @param places           whether a photograph's GPS position is named,
     *                         from a list of towns kept on the server's disk
     * @param placesUrl        where that list is downloaded from, once
     * @param soundtrack       a folder of music played, shuffled, during
     *                         slideshows; blank for none
     * @param labelAll         whether every photograph in the photo roots is
     *                         labelled in the background, for finding them by
     *                         what they show; needs {@code describe}
     * @param labellingMegabits how much of the network that labelling may take
     *                         reading photographs, in megabits a second
     * @param turnByModel      whether that labelling also finds photographs
     *                         stored on their side or upside down, which are
     *                         then shown the right way up
     */
    public record Photos(Path cacheDirectory, long cacheMegabytes, int slideshowSeconds,
            boolean describe, boolean places, String placesUrl, String soundtrack, boolean labelAll,
            int labellingMegabits, boolean turnByModel) {

        public static final int DEFAULT_LABELLING_MEGABITS = 20;

        public static final long DEFAULT_CACHE_MEGABYTES = 2048;
        public static final int DEFAULT_SLIDESHOW_SECONDS = 8;
        /** GeoNames' places of a thousand people or more, free under CC BY 4.0. */
        public static final String DEFAULT_PLACES_URL = "https://download.geonames.org/export/dump/cities1000.zip";
        static final String DEFAULT_CACHE_FOLDER = "photo-cache";

        public Photos {
            cacheMegabytes = Math.max(16, cacheMegabytes);
            slideshowSeconds = Math.clamp(slideshowSeconds, 2, 120);
            placesUrl = placesUrl == null || placesUrl.isBlank() ? DEFAULT_PLACES_URL : placesUrl;
            soundtrack = soundtrack == null ? "" : soundtrack.strip();
            labellingMegabits = Math.clamp(labellingMegabits, 1, 1000);
        }

        /** The soundtrack's folder, if one is set. */
        public Optional<Path> soundtrackFolder() {
            return soundtrack.isEmpty() ? Optional.empty() : Optional.of(Path.of(soundtrack));
        }

        /** Descriptions and places on, from GeoNames. */
        public Photos(Path cacheDirectory, long cacheMegabytes, int slideshowSeconds) {
            this(cacheDirectory, cacheMegabytes, slideshowSeconds, true, true, DEFAULT_PLACES_URL, "", true,
                    DEFAULT_LABELLING_MEGABITS, true);
        }
    }

    /**
     * Finding the titles and posters of TV and movie roots' folders. What is
     * learned is kept in the state folder; the media is only read.
     *
     * @param enabled     whether the server scrapes at all
     * @param services    the metadata database keys and the Ollama endpoint,
     *                    model and key, shared with the ingest tool
     * @param jevApiKey   the decision model's key, which turns on its second
     *                    opinion for titles the matcher would not settle
     * @param jevEndpoint where the decision model answers
     * @param jevModel    which decision model
     * @param ollamaVisionModel the Ollama model that looks at a video's frames
     *                    to tell a cartoon from a live-action film of the
     *                    same name; used where Ollama is set up
     * @param ollamaPricePerMillionTokens what a million of Ollama's tokens
     *                    cost, for the estimate beside the counts; nothing
     *                    for a subscription
     * @param jevPricePerMillionTokens what a million of the decision
     *                    model's tokens cost
     * @param ollamaPriceOnDefapiPerMillionTokens what a million of Ollama's
     *                    tokens would cost on DefAPI, for comparing; nothing
     *                    leaves the comparison out
     * @param pickFilmSearchUrl where a film of today's pick is looked up
     *                    when asked to, with {@code {title}} (and
     *                    {@code {year}}) replaced by the title, URL-encoded;
     *                    empty for none
     * @param pickSeriesSearchUrl the same for a series
     */
    public record Scraping(
            boolean enabled,
            ScraperSettings services,
            Optional<String> jevApiKey,
            String jevEndpoint,
            String jevModel,
            String ollamaVisionModel,
            double ollamaPricePerMillionTokens,
            double jevPricePerMillionTokens,
            double ollamaPriceOnDefapiPerMillionTokens,
            String pickFilmSearchUrl,
            String pickSeriesSearchUrl) {

        public Scraping {
            pickFilmSearchUrl = pickFilmSearchUrl == null ? "" : pickFilmSearchUrl.strip();
            pickSeriesSearchUrl = pickSeriesSearchUrl == null ? "" : pickSeriesSearchUrl.strip();
        }

        /** DefAPI's price for the decision model, in US dollars. */
        public static final double DEFAULT_JEV_PRICE_PER_MILLION_TOKENS = 0.084;

        public static final String DEFAULT_OLLAMA_VISION_MODEL = "gemma4:31b";

        public static final String DEFAULT_JEV_ENDPOINT = "https://api.defapi.org";
        public static final String DEFAULT_JEV_MODEL = "typesafe/jev-1.14.0";

        /** Whether scraping can run: switched on, with a database to ask. */
        public boolean ready() {
            return enabled && services.readyToScrape();
        }
    }

    /**
     * @param bindAddress    the address to listen on; {@code 0.0.0.0} is every
     *                       interface
     * @param listingTimeout how long a request waits for a folder before
     *                       answering "still loading"
     * @param listingMaxAge  how long a listing is served from memory before the
     *                       folder is read again behind it
     * @param backgroundQuiet how long after the last request from a television
     *                       or a browser the background work waits before it
     *                       reads from the shares again
     * @param backgroundPercent the most of the shares' time the background work
     *                       takes while nobody is asking: after each piece it
     *                       rests long enough to keep to this
     */
    public record Server(String bindAddress, int port, Duration listingTimeout, Duration listingMaxAge,
            Duration backgroundQuiet, int backgroundPercent) {

        public static final int DEFAULT_PORT = 8642;

        static Server defaults() {
            return new Server("0.0.0.0", DEFAULT_PORT, Duration.ofSeconds(4), Duration.ofSeconds(60),
                    Duration.ofSeconds(60), 25);
        }
    }

    /**
     * @param watchedFolders       download folders new files are taken from
     * @param ingestedFolder       where a download's original is moved once it
     *                             has been filed — resolved against its watched
     *                             folder, so the move stays on one share
     * @param libraryRoot          the library new files are filed into; by
     *                             default the first media root, and null
     *                             when there is none yet
     * @param seriesFolder         the library folder that holds series
     * @param moviesFolder         the library folder that holds films
     * @param excludedFolders      library folders nothing is ever filed into
     * @param inboxFolder          where a file goes when its place is unclear
     * @param originalsFolder      where in-place conversion moves the original
     * @param workDirectory        local scratch space for copies and encodes
     * @param ffmpeg               the ffmpeg executable
     * @param ffprobe              the ffprobe executable
     * @param ledgerFile           the record of what has been processed
     * @param stableFor            how long a file must have been left alone
     *                             before it counts as finished downloading
     * @param pollInterval         how often watch mode looks again
     * @param ffmpegTimeout        the longest one ffmpeg run may take
     * @param confidenceThreshold  below this, a destination the model picked
     *                             is not trusted and the file goes to the inbox
     * @param subtitleCharset      the encoding assumed for a subtitle file
     *                             that is not valid UTF-8
     * @param scraper              the Ollama endpoint and model, and the
     *                             metadata database keys
     */
    public record Ingest(
            List<Path> watchedFolders,
            String ingestedFolder,
            Path libraryRoot,
            String seriesFolder,
            String moviesFolder,
            List<String> excludedFolders,
            String inboxFolder,
            String originalsFolder,
            Path workDirectory,
            Optional<Path> ffmpeg,
            Optional<Path> ffprobe,
            Path ledgerFile,
            Duration stableFor,
            Duration pollInterval,
            Duration ffmpegTimeout,
            double confidenceThreshold,
            String subtitleCharset,
            ScraperSettings scraper) {
    }

    /**
     * Converting on demand: a video the television cannot play is converted
     * when someone asks to watch it, streamed while that happens, and then put
     * in place of the original, which is deleted once the result has passed
     * every check.
     *
     * @param enabled          off unless the file turns it on, because it
     *                         replaces files in the library
     * @param excludedFolders  folders never converted, relative to a media root
     *                         ({@code camera}, {@code Movies/Kids}) and compared
     *                         without regard to case
     * @param streamOnlyFolders folders, given the same way, whose videos are
     *                         converted only to be watched: streamed, kept in
     *                         the work directory for a while, and never put
     *                         in the library or in the original's place
     * @param workDirectory    local space the live stream and the result are
     *                         written to before the result goes to the library
     * @param ffmpeg           the ffmpeg executable; the ingest tool's when not
     *                         given here
     * @param ffprobe          the ffprobe executable; beside ffmpeg when not given
     * @param minimumFreeSpace bytes the library's disk must keep free beyond the
     *                         converted file, or nothing is put there
     * @param timeout          the longest one conversion may take
     * @param verifyDecode     whether the result is decoded once from end to end
     *                         and refused on any error before the original goes
     * @param subtitleCharset  the encoding assumed for a subtitle file beside
     *                         the original that is not valid UTF-8
     * @param downloadFfmpeg   whether ffmpeg is fetched when it is nowhere on
     *                         this machine
     * @param ffmpegDownloadUrl the release folder it is fetched from, holding
     *                         the archives and their {@code checksums.sha256}
     */
    public record Conversion(
            boolean enabled,
            List<String> excludedFolders,
            List<String> streamOnlyFolders,
            Path workDirectory,
            Optional<Path> ffmpeg,
            Optional<Path> ffprobe,
            long minimumFreeSpace,
            Duration timeout,
            boolean verifyDecode,
            String subtitleCharset,
            boolean downloadFfmpeg,
            String ffmpegDownloadUrl) {

        /** Static Windows and Linux builds, published nightly with their checksums. */
        public static final String DEFAULT_FFMPEG_DOWNLOAD =
                "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/";

        public Conversion {
            excludedFolders = List.copyOf(excludedFolders);
            streamOnlyFolders = List.copyOf(streamOnlyFolders);
        }

        /** Whether ffmpeg and ffprobe are known, without which nothing can be converted. */
        public boolean possible() {
            return ffmpeg.isPresent() && ffprobe.isPresent();
        }

        /**
         * Whether a file at this path, relative to its media root with
         * {@code /} between folders, may be converted.
         */
        public boolean allows(String relativePath) {
            return !within(relativePath, excludedFolders);
        }

        /**
         * Whether a converted file at this path takes the original's place;
         * in a stream-only folder it is only watched.
         */
        public boolean replaces(String relativePath) {
            return !within(relativePath, streamOnlyFolders);
        }

        private static boolean within(String relativePath, List<String> folders) {
            String path = relativePath.replace('\\', '/').toLowerCase(Locale.ROOT);
            for (String listed : folders) {
                String folder = listed.replace('\\', '/').toLowerCase(Locale.ROOT);
                while (folder.endsWith("/")) {
                    folder = folder.substring(0, folder.length() - 1);
                }
                while (folder.startsWith("/")) {
                    folder = folder.substring(1);
                }
                if (!folder.isEmpty() && (path.equals(folder) || path.startsWith(folder + "/"))) {
                    return true;
                }
            }
            return false;
        }
    }

    public TvSettings {
        mediaRoots = List.copyOf(mediaRoots);
        Set<String> normalized = new LinkedHashSet<>();
        for (String name : hiddenFolderNames) {
            normalized.add(name.toLowerCase(Locale.ROOT));
        }
        hiddenFolderNames = Set.copyOf(normalized);
    }

    /** Whether a folder of this name is kept out of sight. */
    public boolean isHidden(String folderName) {
        return folderName.startsWith("_")
                || hiddenFolderNames.contains(folderName.toLowerCase(Locale.ROOT));
    }

    /** Where the file is looked for when no {@code --config} names one. */
    public static Path defaultFile() {
        return DataDirectories.defaultDirectory().resolve(FILE_NAME);
    }

    /**
     * Reads the file, or when there is none yet, writes a new one with no
     * media roots and everything else at its default, for the settings page to
     * fill in. A file that is there but cannot be read is never replaced.
     *
     * @return whether the file was made just now, and the settings
     */
    public static Created readOrCreate(Path file) throws IOException, JsonException {
        if (!Files.exists(file)) {
            JsonObject starter = new JsonObject(Map.of("mediaRoots", new JsonArray(List.of())));
            Path folder = file.toAbsolutePath().getParent();
            if (folder != null) {
                Files.createDirectories(folder);
            }
            JsonFiles.write(file, starter);
            return new Created(true, fromJson(starter, DataDirectories.defaultDirectory()));
        }
        return new Created(false, read(file));
    }

    /** What {@link #readOrCreate} found: settings, and whether their file is new. */
    public record Created(boolean isNew, TvSettings settings) {
    }

    /**
     * Reads the file.
     *
     * @throws IOException   when it is missing or unreadable
     * @throws JsonException when it is not valid JSON
     */
    public static TvSettings read(Path file) throws IOException, JsonException {
        JsonObject document = JsonFiles.readObject(file)
                .orElseThrow(() -> new IOException("There is no configuration at " + file));
        return fromJson(document, DataDirectories.defaultDirectory());
    }

    /**
     * @param defaultStateDirectory used when the document names no state
     *                              directory of its own
     */
    public static TvSettings fromJson(JsonObject document, Path defaultStateDirectory) throws JsonException {
        List<MediaRoot> roots = new ArrayList<>();
        for (JsonObject item : document.objectArray("mediaRoots")) {
            Optional<String> path = item.nonBlankString("path");
            if (path.isEmpty()) {
                continue;
            }
            Path location = Path.of(path.get());
            String name = item.nonBlankString("name").orElseGet(() -> fallbackName(location));
            MediaRootType type = item.string("type").flatMap(MediaRootType::parse).orElse(MediaRootType.GENERAL);
            roots.add(new MediaRoot(name, name, location, type));
        }
        // None yet is allowed: a server just installed is given its roots on its settings page.
        Path stateDirectory = document.nonBlankString("stateDirectory")
                .map(Path::of)
                .orElse(defaultStateDirectory);
        // Its own section now; keys a file still keeps under "ingest", where
        // they lived first, are read from there and move on the next save.
        JsonObject scraperSection = object(document, "scraper");
        JsonObject ingestSection = object(document, "ingest");
        Function<String, Optional<String>> scraperKey = key ->
                scraperSection.nonBlankString(key).or(() -> ingestSection.nonBlankString(key));
        ScraperSettings services = new ScraperSettings(
                true,
                scraperKey.apply("tvdbApiKey"),
                scraperKey.apply("tmdbApiKey"),
                scraperKey.apply("ollamaEndpoint").orElse(null),
                scraperKey.apply("ollamaApiKey"),
                scraperKey.apply("ollamaModel").orElse(null));
        Ingest ingest = readIngest(ingestSection, services, roots.isEmpty() ? null : roots.getFirst().path(),
                stateDirectory);
        Scraping scraping = new Scraping(
                scraperSection.booleanValue("enabled", true),
                services,
                scraperSection.nonBlankString("jevApiKey"),
                scraperSection.nonBlankString("jevEndpoint").orElse(Scraping.DEFAULT_JEV_ENDPOINT),
                scraperSection.nonBlankString("jevModel").orElse(Scraping.DEFAULT_JEV_MODEL),
                scraperSection.nonBlankString("ollamaVisionModel").orElse(Scraping.DEFAULT_OLLAMA_VISION_MODEL),
                number(scraperSection, "ollamaPricePerMillionTokens").filter(value -> value >= 0).orElse(0.0),
                number(scraperSection, "jevPricePerMillionTokens").filter(value -> value >= 0)
                        .orElse(Scraping.DEFAULT_JEV_PRICE_PER_MILLION_TOKENS),
                number(scraperSection, "ollamaPriceOnDefapiPerMillionTokens").filter(value -> value >= 0).orElse(0.0),
                scraperSection.nonBlankString("pickFilmSearchUrl").orElse(""),
                scraperSection.nonBlankString("pickSeriesSearchUrl").orElse(""));
        return new TvSettings(
                roots,
                new LinkedHashSet<>(strings(document, "hiddenFolderNames")),
                stateDirectory,
                readServer(object(document, "server")),
                ingest,
                readConversion(object(document, "conversion"), ingest),
                scraping,
                readPhotos(object(document, "photos"), stateDirectory),
                readMusic(object(document, "music")));
    }

    private static Music readMusic(JsonObject document) {
        return new Music(
                flag(document, "coverArt").orElse(true),
                flag(document, "lyrics").orElse(true),
                document.nonBlankString("coverArtUrl").orElse(Music.DEFAULT_COVER_ART_URL),
                document.nonBlankString("lyricsUrl").orElse(Music.DEFAULT_LYRICS_URL),
                flag(document, "smartSoundtrack").orElse(true),
                flag(document, "artistInfo").orElse(true),
                document.nonBlankString("artistInfoUrl").orElse(Music.DEFAULT_ARTIST_INFO_URL),
                (int) Math.round(number(document, "slideshowEnergy").orElse((double) Music.DEFAULT_SLIDESHOW_ENERGY)),
                // Left out, the usual list; given, even empty, as it is.
                document.get("slideshowSkip").isPresent() ? strings(document, "slideshowSkip")
                        : Music.DEFAULT_SLIDESHOW_SKIP,
                flag(document, "radio").orElse(true),
                document.nonBlankString("radioDirectoryUrl").orElse(Music.DEFAULT_RADIO_DIRECTORY_URL));
    }

    private static Photos readPhotos(JsonObject document, Path stateDirectory) {
        return new Photos(
                document.nonBlankString("cacheDirectory").map(Path::of)
                        .orElseGet(() -> stateDirectory.resolve(Photos.DEFAULT_CACHE_FOLDER)),
                Math.round(number(document, "cacheMegabytes").filter(value -> value > 0)
                        .orElse((double) Photos.DEFAULT_CACHE_MEGABYTES)),
                (int) Math.round(number(document, "slideshowSeconds").filter(value -> value > 0)
                        .orElse((double) Photos.DEFAULT_SLIDESHOW_SECONDS)),
                flag(document, "describe").orElse(true),
                flag(document, "places").orElse(true),
                document.nonBlankString("placesUrl").orElse(Photos.DEFAULT_PLACES_URL),
                document.nonBlankString("soundtrack").orElse(""),
                flag(document, "labelAll").orElse(true),
                (int) Math.round(number(document, "labellingMegabits").filter(value -> value > 0)
                        .orElse((double) Photos.DEFAULT_LABELLING_MEGABITS)),
                flag(document, "turnByModel").orElse(true));
    }

    /**
     * Every setting, in the shape {@link #fromJson} reads, defaults written out:
     * reading the result back gives these settings again.
     */
    public JsonObject toJson() {
        Map<String, JsonValue> document = new LinkedHashMap<>();
        List<JsonValue> roots = new ArrayList<>();
        for (MediaRoot root : mediaRoots) {
            Map<String, JsonValue> item = new LinkedHashMap<>();
            item.put("name", new JsonString(root.displayName()));
            item.put("path", new JsonString(root.path().toString()));
            item.put("type", new JsonString(root.type().name().toLowerCase(Locale.ROOT)));
            roots.add(new JsonObject(item));
        }
        document.put("mediaRoots", new JsonArray(roots));
        document.put("hiddenFolderNames", strings(hiddenFolderNames.stream().sorted().toList()));
        document.put("stateDirectory", new JsonString(stateDirectory.toString()));

        Map<String, JsonValue> serverMembers = new LinkedHashMap<>();
        serverMembers.put("bindAddress", new JsonString(server.bindAddress()));
        serverMembers.put("port", new JsonNumber(server.port()));
        serverMembers.put("listingTimeoutSeconds", seconds(server.listingTimeout()));
        serverMembers.put("listingMaxAgeSeconds", seconds(server.listingMaxAge()));
        serverMembers.put("backgroundQuietSeconds", seconds(server.backgroundQuiet()));
        serverMembers.put("backgroundPercent", new JsonNumber(server.backgroundPercent()));
        document.put("server", new JsonObject(serverMembers));

        Map<String, JsonValue> ingestMembers = new LinkedHashMap<>();
        ingestMembers.put("watchedFolders", strings(ingest.watchedFolders().stream().map(Path::toString).toList()));
        ingestMembers.put("ingestedFolder", new JsonString(ingest.ingestedFolder()));
        if (ingest.libraryRoot() != null) {
            ingestMembers.put("libraryRoot", new JsonString(ingest.libraryRoot().toString()));
        }
        ingestMembers.put("seriesFolder", new JsonString(ingest.seriesFolder()));
        ingestMembers.put("moviesFolder", new JsonString(ingest.moviesFolder()));
        ingestMembers.put("excludedFolders", strings(ingest.excludedFolders()));
        ingestMembers.put("inboxFolder", new JsonString(ingest.inboxFolder()));
        ingestMembers.put("originalsFolder", new JsonString(ingest.originalsFolder()));
        ingestMembers.put("workDirectory", new JsonString(ingest.workDirectory().toString()));
        ingestMembers.put("ffmpegPath", path(ingest.ffmpeg()));
        ingestMembers.put("ffprobePath", path(ingest.ffprobe()));
        ingestMembers.put("ledgerFile", new JsonString(ingest.ledgerFile().toString()));
        ingestMembers.put("stableMinutes", minutes(ingest.stableFor()));
        ingestMembers.put("pollSeconds", seconds(ingest.pollInterval()));
        ingestMembers.put("ffmpegTimeoutMinutes", minutes(ingest.ffmpegTimeout()));
        ingestMembers.put("confidenceThreshold", new JsonNumber(ingest.confidenceThreshold()));
        ingestMembers.put("subtitleCharset", new JsonString(ingest.subtitleCharset()));
        document.put("ingest", new JsonObject(ingestMembers));

        Map<String, JsonValue> scraperMembers = new LinkedHashMap<>();
        ScraperSettings services = scraping.services();
        scraperMembers.put("enabled", new JsonBoolean(scraping.enabled()));
        scraperMembers.put("tmdbApiKey", new JsonString(services.tmdbApiKey().orElse("")));
        scraperMembers.put("tvdbApiKey", new JsonString(services.tvdbApiKey().orElse("")));
        scraperMembers.put("ollamaEndpoint", new JsonString(services.ollamaEndpoint()));
        scraperMembers.put("ollamaModel", new JsonString(services.ollamaModel()));
        scraperMembers.put("ollamaApiKey", new JsonString(services.ollamaApiKey().orElse("")));
        scraperMembers.put("ollamaVisionModel", new JsonString(scraping.ollamaVisionModel()));
        scraperMembers.put("jevApiKey", new JsonString(scraping.jevApiKey().orElse("")));
        scraperMembers.put("jevEndpoint", new JsonString(scraping.jevEndpoint()));
        scraperMembers.put("jevModel", new JsonString(scraping.jevModel()));
        scraperMembers.put("ollamaPricePerMillionTokens", new JsonNumber(scraping.ollamaPricePerMillionTokens()));
        scraperMembers.put("jevPricePerMillionTokens", new JsonNumber(scraping.jevPricePerMillionTokens()));
        scraperMembers.put("ollamaPriceOnDefapiPerMillionTokens",
                new JsonNumber(scraping.ollamaPriceOnDefapiPerMillionTokens()));
        scraperMembers.put("pickFilmSearchUrl", new JsonString(scraping.pickFilmSearchUrl()));
        scraperMembers.put("pickSeriesSearchUrl", new JsonString(scraping.pickSeriesSearchUrl()));
        document.put("scraper", new JsonObject(scraperMembers));

        Map<String, JsonValue> conversionMembers = new LinkedHashMap<>();
        conversionMembers.put("enabled", new JsonBoolean(conversion.enabled()));
        conversionMembers.put("excludedFolders", strings(conversion.excludedFolders()));
        conversionMembers.put("streamOnlyFolders", strings(conversion.streamOnlyFolders()));
        conversionMembers.put("workDirectory", new JsonString(conversion.workDirectory().toString()));
        // Blank while it is the ingest tool's, so that changing that one keeps
        // changing both.
        boolean ownTools = !conversion.ffmpeg().equals(ingest.ffmpeg())
                || !conversion.ffprobe().equals(ingest.ffprobe());
        conversionMembers.put("ffmpegPath", ownTools ? path(conversion.ffmpeg()) : new JsonString(""));
        conversionMembers.put("ffprobePath", ownTools ? path(conversion.ffprobe()) : new JsonString(""));
        conversionMembers.put("minimumFreeSpaceGb",
                new JsonNumber(conversion.minimumFreeSpace() / 1024.0 / 1024.0 / 1024.0));
        conversionMembers.put("timeoutMinutes", minutes(conversion.timeout()));
        conversionMembers.put("verifyDecode", new JsonBoolean(conversion.verifyDecode()));
        conversionMembers.put("subtitleCharset", new JsonString(conversion.subtitleCharset()));
        conversionMembers.put("downloadFfmpeg", new JsonBoolean(conversion.downloadFfmpeg()));
        conversionMembers.put("ffmpegDownloadUrl", new JsonString(conversion.ffmpegDownloadUrl()));
        document.put("conversion", new JsonObject(conversionMembers));

        Map<String, JsonValue> photoMembers = new LinkedHashMap<>();
        photoMembers.put("slideshowSeconds", new JsonNumber(photos.slideshowSeconds()));
        photoMembers.put("cacheMegabytes", new JsonNumber(photos.cacheMegabytes()));
        photoMembers.put("cacheDirectory", new JsonString(photos.cacheDirectory().toString()));
        photoMembers.put("describe", new JsonBoolean(photos.describe()));
        photoMembers.put("places", new JsonBoolean(photos.places()));
        photoMembers.put("placesUrl", new JsonString(photos.placesUrl()));
        photoMembers.put("soundtrack", new JsonString(photos.soundtrack()));
        photoMembers.put("labelAll", new JsonBoolean(photos.labelAll()));
        photoMembers.put("labellingMegabits", new JsonNumber(photos.labellingMegabits()));
        photoMembers.put("turnByModel", new JsonBoolean(photos.turnByModel()));
        document.put("photos", new JsonObject(photoMembers));
        Map<String, JsonValue> musicMembers = new LinkedHashMap<>();
        musicMembers.put("coverArt", new JsonBoolean(music.coverArt()));
        musicMembers.put("lyrics", new JsonBoolean(music.lyrics()));
        musicMembers.put("coverArtUrl", new JsonString(music.coverArtUrl()));
        musicMembers.put("lyricsUrl", new JsonString(music.lyricsUrl()));
        musicMembers.put("smartSoundtrack", new JsonBoolean(music.smartSoundtrack()));
        musicMembers.put("artistInfo", new JsonBoolean(music.artistInfo()));
        musicMembers.put("artistInfoUrl", new JsonString(music.artistInfoUrl()));
        musicMembers.put("slideshowEnergy", new JsonNumber(music.slideshowEnergy()));
        musicMembers.put("slideshowSkip", strings(music.slideshowSkip()));
        musicMembers.put("radio", new JsonBoolean(music.radio()));
        musicMembers.put("radioDirectoryUrl", new JsonString(music.radioDirectoryUrl()));
        document.put("music", new JsonObject(musicMembers));
        return new JsonObject(document);
    }

    private static JsonArray strings(List<String> values) {
        return new JsonArray(values.stream().<JsonValue>map(JsonString::new).toList());
    }

    private static JsonString path(Optional<Path> path) {
        return new JsonString(path.map(Path::toString).orElse(""));
    }

    private static JsonNumber seconds(Duration duration) {
        return new JsonNumber(duration.toMillis() / 1000.0);
    }

    private static JsonNumber minutes(Duration duration) {
        return new JsonNumber(duration.toMillis() / 60_000.0);
    }

    private static Conversion readConversion(JsonObject document, Ingest ingest) {
        Optional<Path> ownFfmpeg = document.nonBlankString("ffmpegPath").map(Path::of);
        Optional<Path> ffmpeg = ownFfmpeg.or(ingest::ffmpeg);
        Optional<Path> ffprobe = document.nonBlankString("ffprobePath").map(Path::of)
                .or(() -> ownFfmpeg.isPresent() ? ownFfmpeg.map(TvSettings::probeBeside) : ingest.ffprobe());
        return new Conversion(
                document.get("enabled").map(value -> value instanceof JsonBoolean(boolean on) && on).orElse(false),
                strings(document, "excludedFolders"),
                strings(document, "streamOnlyFolders"),
                document.nonBlankString("workDirectory").map(Path::of)
                        .orElseGet(() -> Path.of(System.getProperty("java.io.tmpdir"), "aurora-tv-convert")),
                ffmpeg,
                ffprobe,
                Math.round(number(document, "minimumFreeSpaceGb").filter(value -> value >= 0).orElse(20.0)
                        * 1024 * 1024 * 1024),
                minutes(document, "timeoutMinutes", Duration.ofHours(4)),
                document.get("verifyDecode").map(value -> !(value instanceof JsonBoolean(boolean on)) || on)
                        .orElse(true),
                document.nonBlankString("subtitleCharset").orElse(ingest.subtitleCharset()),
                document.get("downloadFfmpeg").map(value -> !(value instanceof JsonBoolean(boolean on)) || on)
                        .orElse(true),
                document.nonBlankString("ffmpegDownloadUrl").orElse(Conversion.DEFAULT_FFMPEG_DOWNLOAD));
    }

    private static Server readServer(JsonObject document) {
        Server defaults = Server.defaults();
        return new Server(
                document.nonBlankString("bindAddress").orElse(defaults.bindAddress()),
                document.longValue("port").map(Long::intValue).filter(port -> port >= 0 && port <= 65535)
                        .orElse(defaults.port()),
                seconds(document, "listingTimeoutSeconds", defaults.listingTimeout()),
                seconds(document, "listingMaxAgeSeconds", defaults.listingMaxAge()),
                seconds(document, "backgroundQuietSeconds", defaults.backgroundQuiet()),
                document.longValue("backgroundPercent").map(Long::intValue)
                        .filter(percent -> percent >= 1 && percent <= 100)
                        .orElse(defaults.backgroundPercent()));
    }

    private static Ingest readIngest(JsonObject document, ScraperSettings scraper, Path firstRoot,
            Path stateDirectory) {
        Optional<Path> ffmpeg = document.nonBlankString("ffmpegPath").map(Path::of);
        Optional<Path> ffprobe = document.nonBlankString("ffprobePath").map(Path::of)
                .or(() -> ffmpeg.map(TvSettings::probeBeside));
        return new Ingest(
                strings(document, "watchedFolders").stream().map(Path::of).toList(),
                document.nonBlankString("ingestedFolder").orElse("_ingested"),
                document.nonBlankString("libraryRoot").map(Path::of).orElse(firstRoot),
                document.nonBlankString("seriesFolder").orElse("Series"),
                document.nonBlankString("moviesFolder").orElse("Movies"),
                strings(document, "excludedFolders"),
                document.nonBlankString("inboxFolder").orElse("_inbox"),
                document.nonBlankString("originalsFolder").orElse("_originals"),
                document.nonBlankString("workDirectory").map(Path::of)
                        .orElseGet(() -> Path.of(System.getProperty("java.io.tmpdir"), "aurora-ingest")),
                ffmpeg,
                ffprobe,
                document.nonBlankString("ledgerFile").map(Path::of)
                        .orElseGet(() -> stateDirectory.resolve("ingest-ledger.json")),
                minutes(document, "stableMinutes", Duration.ofMinutes(5)),
                seconds(document, "pollSeconds", Duration.ofMinutes(5)),
                minutes(document, "ffmpegTimeoutMinutes", Duration.ofMinutes(15)),
                number(document, "confidenceThreshold").filter(value -> value >= 0 && value <= 1).orElse(0.7),
                document.nonBlankString("subtitleCharset").orElse("windows-1250"),
                scraper);
    }

    /** {@code ffprobe} ships in the same folder as {@code ffmpeg}, under the same extension. */
    private static Path probeBeside(Path ffmpeg) {
        String name = ffmpeg.getFileName().toString();
        String probe = name.toLowerCase(Locale.ROOT).endsWith(".exe") ? "ffprobe.exe" : "ffprobe";
        return ffmpeg.resolveSibling(probe);
    }

    private static String fallbackName(Path location) {
        Path name = location.getFileName();
        return name == null ? location.toString() : name.toString();
    }

    // -- reading ---------------------------------------------------------------

    private static JsonObject object(JsonObject document, String key) {
        return document.get(key)
                .flatMap(value -> value instanceof JsonObject object
                        ? Optional.of(object)
                        : Optional.<JsonObject>empty())
                .orElseGet(() -> new JsonObject(Map.of()));
    }

    private static List<String> strings(JsonObject document, String key) {
        List<String> values = new ArrayList<>();
        Optional<JsonValue> array = document.get(key);
        if (array.isPresent() && array.get() instanceof JsonArray(List<JsonValue> elements)) {
            for (JsonValue element : elements) {
                if (element instanceof JsonString(String text) && !text.isBlank()) {
                    values.add(text.trim());
                }
            }
        }
        return values;
    }

    private static Optional<Boolean> flag(JsonObject document, String key) {
        return document.get(key).flatMap(value -> value instanceof JsonBoolean(boolean on)
                ? Optional.of(on)
                : Optional.<Boolean>empty());
    }

    private static Optional<Double> number(JsonObject document, String key) {
        return document.get(key).flatMap(value -> value instanceof JsonNumber(double number)
                ? Optional.of(number)
                : Optional.<Double>empty());
    }

    private static Duration seconds(JsonObject document, String key, Duration fallback) {
        return number(document, key).filter(value -> value > 0)
                .map(value -> Duration.ofMillis(Math.round(value * 1000)))
                .orElse(fallback);
    }

    private static Duration minutes(JsonObject document, String key, Duration fallback) {
        return number(document, key).filter(value -> value >= 0)
                .map(value -> Duration.ofMillis(Math.round(value * 60_000)))
                .orElse(fallback);
    }
}

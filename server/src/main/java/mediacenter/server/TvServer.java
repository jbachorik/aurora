package mediacenter.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import mediacenter.config.TvSettings;
import mediacenter.convert.ConversionPlan;
import mediacenter.history.ResumePoint;
import mediacenter.json.Json;
import mediacenter.json.JsonException;
import mediacenter.json.JsonValue;
import mediacenter.json.JsonValue.JsonArray;
import mediacenter.json.JsonValue.JsonBoolean;
import mediacenter.json.JsonValue.JsonNull;
import mediacenter.json.JsonValue.JsonNumber;
import mediacenter.json.JsonValue.JsonObject;
import mediacenter.json.JsonValue.JsonString;
import mediacenter.media.ArtworkResolver;
import mediacenter.media.AudioTags;
import mediacenter.media.DisplayNames;
import mediacenter.media.EpisodeOrder;
import mediacenter.media.ExifDetails;
import mediacenter.media.FilmParts;
import mediacenter.media.Mp4Cut;
import mediacenter.media.MediaRoot;
import mediacenter.media.MediaRootType;
import mediacenter.media.ParentPrefixes;
import mediacenter.media.TvReadiness;
import mediacenter.media.VideoFiles;
import mediacenter.scrape.EpisodeDetails;
import mediacenter.scrape.EpisodeTags;
import mediacenter.scrape.ScrapedMetadata;
import mediacenter.scrape.ScrapedMetadataStore;
import mediacenter.scrape.TmdbClient;
import mediacenter.scrape.OllamaTitleService;
import mediacenter.scrape.VisionPhotoDescriber;
import mediacenter.server.ByteRange.Request;
import mediacenter.server.Library.Location;
import mediacenter.server.Listings.Entry;
import mediacenter.server.Listings.Listing;
import mediacenter.server.MediaFacts.Fact;

/**
 * The television server: the library over HTTP, for a television's browser.
 *
 * <ul>
 *   <li>{@code GET  /}                 — the ten-foot web page</li>
 *   <li>{@code GET  /api/ls?path=}     — one folder: its sub-folders and videos</li>
 *   <li>{@code GET  /api/continue}     — Continue watching: series to go on with, films stopped part-way</li>
 *   <li>{@code GET  /api/picks}        — Today's pick: films and series the library lacks, chosen for its taste; POST turns one down</li>
 *   <li>{@code GET  /media?path=}      — a file, with Range support</li>
 *   <li>{@code GET  /art?path=}        — the artwork of a folder or a video</li>
 *   <li>{@code POST /api/progress}     — {@code {"path", "position", "duration"}}</li>
 * </ul>
 *
 * <p>Built like the remote control: the JDK's own {@code jdk.httpserver}, one
 * virtual thread per request, the application's own JSON. Nothing is converted
 * on the way out — a file is sent as it is on disk, and whether a television
 * can play it is said in the listing. And as with the remote control there is
 * no authentication: this is for the home network the television sits on.
 */
public final class TvServer implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(TvServer.class.getName());

    private static final int MAX_REQUEST_BYTES = 16 * 1024;

    /** More videos than any one folder of films or a series holds. */
    private static final int MAX_MARKED_AT_ONCE = 20_000;

    /** A whole configuration, which is larger than any other request. */
    private static final int MAX_SETTINGS_BYTES = 256 * 1024;

    /** Where the conversions' swaps under way are written down, in the state directory. */
    static final String CONVERSION_JOURNAL = "tv-conversions.json";

    /** Bytes moved per read. Large enough to be efficient, small enough that a film never sits in memory. */
    private static final int COPY_BUFFER_BYTES = 256 * 1024;

    /** How long the folder picker waits for a folder to be listed. */
    private static final int BROWSE_TIMEOUT_SECONDS = 15;

    private static final byte[] NOT_FOUND_PAGE = ("<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
            + "<title>Aurora</title><style>body{background:#111;color:#eee;font:2vw sans-serif;padding:4vw}"
            + "a{display:inline-block;margin:1vw 2vw 0 0;padding:1vw 2vw;border:0.2vw solid #f5b041;"
            + "border-radius:0.6vw;color:#eee;text-decoration:none}a:focus,a:hover{background:#f5b041;color:#111}"
            + "</style></head><body><p>There is no page at this address.</p>"
            + "<a href=\"/\">Library</a><a href=\"/settings\">Settings</a>"
            + "<a href=\"/tv/\">Television</a></body></html>")
            .getBytes(StandardCharsets.UTF_8);

    private static final Map<String, String> CONTENT_TYPES = Map.ofEntries(
            Map.entry("html", "text/html; charset=utf-8"),
            Map.entry("js", "text/javascript; charset=utf-8"),
            Map.entry("css", "text/css; charset=utf-8"),
            Map.entry("mp4", "video/mp4"),
            Map.entry("mp3", "audio/mpeg"),
            Map.entry("m4a", "audio/mp4"),
            Map.entry("aac", "audio/aac"),
            Map.entry("flac", "audio/flac"),
            Map.entry("ogg", "audio/ogg"),
            Map.entry("oga", "audio/ogg"),
            Map.entry("opus", "audio/ogg"),
            Map.entry("wav", "audio/wav"),
            Map.entry("m3u8", "application/vnd.apple.mpegurl"),
            Map.entry("m4s", "video/iso.segment"),
            Map.entry("m4v", "video/mp4"),
            Map.entry("mov", "video/quicktime"),
            Map.entry("mkv", "video/x-matroska"),
            Map.entry("webm", "video/webm"),
            Map.entry("avi", "video/x-msvideo"),
            Map.entry("ts", "video/mp2t"),
            Map.entry("mpg", "video/mpeg"),
            Map.entry("mpeg", "video/mpeg"),
            Map.entry("vtt", "text/vtt; charset=utf-8"),
            Map.entry("srt", "application/x-subrip; charset=utf-8"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("png", "image/png"),
            Map.entry("svg", "image/svg+xml"));

    /** Beside videos, the only files handed out: a video's subtitles. */
    private static final Set<String> SUBTITLE_EXTENSIONS = Set.of("vtt", "srt");

    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    /** Where televisions have asked from since the server started. */
    private final Set<InetAddress> televisions = ConcurrentHashMap.newKeySet();
    private final Library library;
    private final TitleScraping scraping;
    /** When the background work may read the shares: not while someone is using the server. */
    private final ShareTurns turns;
    private final Listings listings;
    private final MediaFacts facts;
    private final ViewingState viewing;
    private final FolderPlaces folderPlaces;
    private final Conversions conversions;
    private final Photos photos;
    private final Soundtrack soundtrack;
    private final Optional<Path> soundtrackFolder;
    private final Optional<SmartSoundtrack> smartSoundtrack;
    private final MusicVideos musicVideos;
    private final Optional<PhotoLabeller> labeller;
    private final PhotoSearch photoSearch;
    private final MusicPlaylist playlists;
    private final MoodTopics topics;
    private final ManualLabels manualLabels;
    private final SetAside setAside;
    private final MusicMix mixes;
    private final TrackTempo tempos;
    private final TempoPass tempoPass;
    private final Optional<TrackMoods> trackMoods;
    private final Progress progress = new Progress();
    private final Map<Path, Soundtrack> musicTracks = new ConcurrentHashMap<>();
    private final Optional<MusicCovers> covers;
    private final Optional<MusicLyrics> lyrics;
    private final boolean radioOn;
    private final RadioStations stations;
    private final RadioDirectory radioDirectory;
    private final Path stateDirectory;
    private final RadioLikeness radioLikeness;
    /** Today's pick of films and series, where TMDB can be asked for recommendations. */
    private final Optional<DailyPick> dailyPick;
    private final RadioRelay radioRelay;
    private final Optional<ArtistInfo> artists;
    /** Kept to be closed with the server; tests hand in their own and have none. */
    private Optional<ConversionTools> tools = Optional.empty();
    private Optional<SettingsPage> settingsPage = Optional.empty();
    private final TvSettings settings;

    public TvServer(TvSettings settings) throws IOException {
        this(settings, Optional.empty());
    }

    /**
     * @param settingsPage reads and changes the configuration file from the
     *                     settings page; without one the page can only look
     */
    public TvServer(TvSettings settings, Optional<SettingsPage> settingsPage) throws IOException {
        this(settings,
                new Listings(settings::isHidden, settings.server().listingTimeout(), settings.server().listingMaxAge()),
                new MediaFacts(settings.stateDirectory().resolve("tv-media-facts.json")),
                ConversionTools.forSettings(settings));
        this.settingsPage = settingsPage;
    }

    private TvServer(TvSettings settings, Listings listings, MediaFacts facts, ConversionTools tools)
            throws IOException {
        this(settings, listings, facts, replaced -> new Conversions(settings.conversion(),
                settings.stateDirectory().resolve(CONVERSION_JOURNAL), tools, tools::ffmpeg, replaced));
        this.tools = Optional.of(tools);
    }

    /**
     * @param conversions makes the conversion manager, given what to do when
     *                    a converted file has taken another's place
     */
    TvServer(TvSettings settings, Listings listings, MediaFacts facts,
            Function<BiConsumer<Path, Path>, Conversions> conversions) throws IOException {
        this.settings = settings;
        this.library = new Library(settings);
        this.turns = new ShareTurns(settings.server().backgroundQuiet(), settings.server().backgroundPercent());
        // Identifying titles reads the videos in the background: a header for
        // the running time, frames to tell a cartoon. Each read waits its turn.
        FrameGrabber grabber = new FrameGrabber(() -> tools.flatMap(ConversionTools::ffmpeg), this::durationOf);
        this.scraping = new TitleScraping(settings,
                video -> turns.quietly(() -> durationOf(video), Optional.empty()),
                (video, count) -> turns.quietly(() -> grabber.frames(video, count), List.of()));
        this.listings = listings;
        this.facts = facts;
        this.viewing = new ViewingState(settings.stateDirectory());
        Optional<Places> places = places(settings);
        this.photos = new Photos(settings.photos(), () -> tools.flatMap(ConversionTools::ffmpeg),
                settings::isHidden, executor, Clock.systemUTC(), describer(settings), places);
        this.folderPlaces = new FolderPlaces(settings.stateDirectory(), textModel(settings).map(model -> (prompt, subject) ->
                model.answer(prompt, subject, MODEL_ANSWER_AT_MOST)),
                places.map(known -> new FolderPlaces.Gazetteer() {
                    @Override
                    public boolean ready() {
                        return known.ready();
                    }

                    @Override
                    public Optional<String> town(String name, String countryCode) {
                        return known.town(name, countryCode);
                    }
                }),
                photos::labels, this::folderNames, Duration.ofSeconds(5));
        this.soundtrack = new Soundtrack(settings.photos().soundtrackFolder(), Clock.systemUTC(),
                Optional.of(settings.stateDirectory().resolve("soundtrack-tracks.json")));
        this.soundtrackFolder = settings.photos().soundtrackFolder().map(path -> path.toAbsolutePath().normalize());
        this.smartSoundtrack = smartSoundtrack(settings);
        this.musicVideos = new MusicVideos(settings.stateDirectory().resolve(MusicVideos.FOLDER),
                () -> tools.flatMap(ConversionTools::ffmpeg));
        this.labeller = labeller(settings);
        this.manualLabels = new ManualLabels(settings.stateDirectory());
        this.setAside = new SetAside(settings.stateDirectory());
        photos.knownBy(this::knownOutside);
        this.photoSearch = new PhotoSearch(textModel(settings).map(model -> (prompt, subject) ->
                model.answer(prompt, subject, MODEL_ANSWER_AT_MOST)), this::photoLabels, ZoneId.systemDefault());
        this.playlists = new MusicPlaylist(textModel(settings).map(model -> (prompt, subject) ->
                model.answer(prompt, subject, MODEL_ANSWER_AT_MOST)), new Random());
        this.tempos = new TrackTempo(settings.stateDirectory(), () -> tools.flatMap(ConversionTools::ffmpeg));
        this.mixes = new MusicMix(settings.stateDirectory().resolve(MusicMix.FOLDER),
                () -> tools.flatMap(ConversionTools::ffmpeg), tempos, this::durationOf);
        this.tempoPass = new TempoPass(soundtrack::tracks, soundtrack::file, tempos, turns);
        this.trackMoods = trackMoods(settings);
        this.topics = new MoodTopics(settings.stateDirectory(), textModel(settings).map(model -> (prompt, subject) ->
                model.answer(prompt, subject, MODEL_ANSWER_AT_MOST)), playlists, photoSearch, this::labelledMusic,
                this::photoLabels, ZoneId.systemDefault(), Clock.systemUTC());
        this.covers = settings.music().coverArt()
                ? Optional.of(MusicCovers.online(settings.stateDirectory().resolve(COVERS_FOLDER),
                        URI.create(settings.music().coverArtUrl()), Clock.systemUTC()))
                : Optional.empty();
        this.lyrics = settings.music().lyrics()
                ? Optional.of(MusicLyrics.online(settings.stateDirectory().resolve(LYRICS_FOLDER),
                        URI.create(settings.music().lyricsUrl()), Clock.systemUTC()))
                : Optional.empty();
        this.radioOn = settings.music().radio();
        this.stations = new RadioStations(settings.stateDirectory());
        this.radioDirectory = RadioDirectory.online(URI.create(settings.music().radioDirectoryUrl()));
        this.stateDirectory = settings.stateDirectory();
        this.radioLikeness = new RadioLikeness(() -> smartSoundtrack.map(SmartSoundtrack::labelsByAlbum)
                .orElseGet(() -> SmartSoundtrack.labelsByAlbumIn(stateDirectory)),
                textModel(settings).map(model -> (prompt, subject) -> model.answer(prompt, subject, MODEL_ANSWER_AT_MOST)));
        this.radioRelay = new RadioRelay(Clock.systemUTC());
        this.dailyPick = settings.scraping().services().tmdbApiKey().map(TmdbClient::new).map(tmdb ->
                new DailyPick(settings.stateDirectory(), this::ownedTitles,
                        (kind, id) -> kind == DailyPick.Kind.FILM ? tmdb.recommendedMovies(id) : tmdb.recommendedSeries(id),
                        textModel(settings).map(model -> (prompt, subject) ->
                                model.answer(prompt, subject, MODEL_ANSWER_AT_MOST)),
                        Clock.systemDefaultZone()));
        this.artists = settings.music().artistInfo()
                ? Optional.of(ArtistInfo.online(settings.stateDirectory().resolve(ARTISTS_FOLDER),
                        URI.create(settings.music().artistInfoUrl()), textModel(settings).map(model -> (prompt, subject) ->
                                model.answer(prompt, subject, MODEL_ANSWER_AT_MOST)), Clock.systemUTC()))
                : Optional.empty();
        this.conversions = conversions.apply((from, to) -> {
            viewing.move(from, to);
            listings.forget(from.getParent());
        });
        this.server = HttpServer.create(
                new InetSocketAddress(settings.server().bindAddress(), settings.server().port()), 0);
        server.setExecutor(executor);
        server.createContext("/", asked(this::handlePage));
        server.createContext("/api/ls", asked(this::handleList));
        server.createContext("/api/continue", asked(this::handleContinue));
        server.createContext("/api/picks", asked(this::handlePicks));
        server.createContext("/api/progress", asked(this::handleProgress));
        server.createContext("/api/watched", asked(this::handleWatched));
        server.createContext("/api/labels", asked(this::handleLabels));
        server.createContext("/media", asked(this::handleMedia));
        server.createContext("/api/start", asked(this::handleStart));
        server.createContext("/art", asked(this::handleArtwork));
        server.createContext("/api/convert", asked(this::handleConvert));
        server.createContext("/live/", asked(this::handleLive));
        server.createContext("/api/settings", asked(this::handleSettings));
        server.createContext("/api/browse", asked(this::handleBrowse));
        server.createContext("/api/usage", guarded(this::handleUsage));
        server.createContext("/api/status", guarded(this::handleStatus));
        server.createContext("/api/tv-log", guarded(this::handleTelevisionLog));
        server.createContext("/api/pages-version", guarded(this::handlePagesVersion));
        server.createContext("/api/track-length", asked(this::handleTrackLength));
        server.createContext("/music-video", asked(this::handleMusicVideo));
        server.createContext("/api/photo-search", asked(this::handlePhotoSearch));
        server.createContext("/api/playlist", asked(this::handlePlaylist));
        server.createContext("/mix/", asked(this::handleMix));
        server.createContext("/api/mix", asked(this::handleFolderMix));
        server.createContext("/api/progress-of", asked(this::handleProgressOf));
        server.createContext("/photo", asked(this::handlePhoto));
        server.createContext("/api/photos", asked(this::handlePhotos));
        server.createContext("/api/photo-info", asked(this::handlePhotoInfo));
        server.createContext("/api/photo-details", asked(this::handlePhotoDetails));
        server.createContext("/api/music-details", asked(this::handleMusicDetails));
        server.createContext("/api/soundtrack", asked(this::handleSoundtrackList));
        server.createContext("/api/tracks", asked(this::handleTracks));
        server.createContext("/api/lyrics", asked(this::handleLyrics));
        server.createContext("/api/radio", asked(this::handleRadio));
        server.createContext("/radio/stream", asked(this::handleRadioStream));
        server.createContext("/soundtrack", asked(this::handleSoundtrack));
    }

    /** The size a photograph is made for when the page does not say. */
    private static final int PHOTO_WIDTH = 1920;
    private static final int PHOTO_HEIGHT = 1080;

    /** How many of a slideshow's photographs one answer carries. */
    private static final int PHOTOS_AT_ONCE = 500;

    /** A photograph made small enough for the screen whose size the page gives. */
    private void handlePhoto(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondText(exchange, 405, "Method not allowed");
            return;
        }
        Map<String, String> query = query(exchange);
        Optional<Location> location = library.resolve(query.getOrDefault("path", ""));
        if (location.isEmpty() || !PhotoFormats.isPhotoFileName(location.get().name())) {
            respondText(exchange, 404, "Not found");
            return;
        }
        Optional<Path> copy = photos.copy(location.get().path(),
                number(query.get("w")).orElse(PHOTO_WIDTH), number(query.get("h")).orElse(PHOTO_HEIGHT));
        if (copy.isEmpty()) {
            exchange.getResponseHeaders().set("Cache-Control", "max-age=300");
            respondText(exchange, 404, "This photograph cannot be read");
            return;
        }
        sendFile(exchange, copy.get(), "max-age=86400");
    }

    /** Ollama's vision model writing lines about photographs, where it is set up and wanted. */
    private Optional<PhotoNotes.Describer> describer(TvSettings settings) {
        if (!settings.photos().describe() || !settings.scraping().services().ollamaConfigured()) {
            return Optional.empty();
        }
        VisionPhotoDescriber describer = new VisionPhotoDescriber(settings.scraping().services().ollamaEndpoint(),
                settings.scraping().services().ollamaApiKey(), settings.scraping().ollamaVisionModel(), scraping.usage());
        return Optional.of(describer::describe);
    }

    /** Every photograph labelled in the background, where wanted and the vision model is set up. */
    private Optional<PhotoLabeller> labeller(TvSettings settings) {
        if (!settings.photos().describe() || !settings.photos().labelAll()
                || !settings.scraping().services().ollamaConfigured()) {
            return Optional.empty();
        }
        VisionPhotoDescriber vision = new VisionPhotoDescriber(settings.scraping().services().ollamaEndpoint(),
                settings.scraping().services().ollamaApiKey(), settings.scraping().ollamaVisionModel(), scraping.usage());
        return Optional.of(new PhotoLabeller(photos,
                (jpeg, known) -> vision.label(jpeg, known).map(found -> new PhotoLabeller.Label(found.description(), found.tags(),
                        found.people())),
                settings.photos().turnByModel() ? Optional.of(new PhotoTurns.Turner() {
                    @Override
                    public Optional<Integer> turn(byte[] jpeg) {
                        return vision.turn(jpeg);
                    }

                    @Override
                    public Optional<Integer> upright(byte[] grid) {
                        return vision.upright(grid);
                    }
                }) : Optional.empty(),
                () -> library.roots().stream().filter(root -> root.type() == MediaRootType.PHOTOS)
                        .map(MediaRoot::path).toList(),
                settings::isHidden, settings.photos().labellingMegabits(), turns));
    }

    /** Ollama's text model, where it is set up. */
    private Optional<OllamaTitleService> textModel(TvSettings settings) {
        if (!settings.scraping().services().ollamaConfigured()) {
            return Optional.empty();
        }
        return Optional.of(new OllamaTitleService(settings.scraping().services().ollamaEndpoint(),
                settings.scraping().services().ollamaApiKey(), settings.scraping().services().ollamaModel(),
                scraping.usage()));
    }

    /** Ollama's text model choosing slideshows' music, where it is set up, wanted, and there is music to choose. */
    private Optional<SmartSoundtrack> smartSoundtrack(TvSettings settings) {
        if (!settings.music().smartSoundtrack() || settings.photos().soundtrackFolder().isEmpty()
                || !settings.scraping().services().ollamaConfigured()) {
            return Optional.empty();
        }
        OllamaTitleService model = new OllamaTitleService(settings.scraping().services().ollamaEndpoint(),
                settings.scraping().services().ollamaApiKey(), settings.scraping().services().ollamaModel(),
                scraping.usage());
        return Optional.of(new SmartSoundtrack(settings.stateDirectory(),
                (prompt, subject) -> model.answer(prompt, subject, MODEL_ANSWER_AT_MOST), Clock.systemUTC()));
    }

    /** Ollama's text model labelling each track of the slideshows' music, where both are set up. */
    private Optional<TrackMoods> trackMoods(TvSettings settings) {
        if (!settings.music().smartSoundtrack() || settings.photos().soundtrackFolder().isEmpty()) {
            return Optional.empty();
        }
        return textModel(settings).map(model -> new TrackMoods(settings.stateDirectory(),
                settings.photos().soundtrackFolder().get(),
                (prompt, subject) -> model.answer(prompt, subject, MODEL_ANSWER_AT_MOST), soundtrack::tracks));
    }

    /** How long the text model may take over one answer about music. */
    private static final Duration MODEL_ANSWER_AT_MOST = Duration.ofSeconds(60);

    /** How many of a slideshow's photographs are looked at to tell the model about them. */
    private static final int PHOTOS_TOLD = 60;

    /** What the model is told about the photographs below a folder, once they are all found. */
    private SmartSoundtrack.Photographs photographs(Location location) {
        Instant until = Instant.now().plus(SmartSoundtrack.CHOOSING_AT_MOST);
        Photos.Page page = photos.page(location.path(), 0, Integer.MAX_VALUE);
        while (!page.complete() && Instant.now().isBefore(until)) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            page = photos.page(location.path(), 0, Integer.MAX_VALUE);
        }
        List<String> all = page.photos();
        List<Long> taken = new ArrayList<>();
        List<String> places = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        int step = Math.max(1, all.size() / PHOTOS_TOLD);
        for (int i = 0; i < all.size(); i += step) {
            photos.known(location.path().resolve(all.get(i))).ifPresent(about -> {
                taken.add(about.taken());
                about.place().ifPresent(places::add);
                about.description().filter(line -> lines.size() < SmartSoundtrack.LINES_TOLD).ifPresent(lines::add);
            });
        }
        return new SmartSoundtrack.Photographs(location.relative(), Math.max(all.size(), page.found()), taken,
                SmartSoundtrack.commonest(places), lines);
    }

    /** The list of towns photographs are placed by, kept in the state folder, where wanted. */
    private static Optional<Places> places(TvSettings settings) {
        if (!settings.photos().places()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Places(settings.stateDirectory().resolve(PLACES_FOLDER),
                    URI.create(settings.photos().placesUrl())));
        } catch (IllegalArgumentException e) {
            LOG.warning(() -> "The list of towns' address is not one: " + settings.photos().placesUrl());
            return Optional.empty();
        }
    }

    static final String PLACES_FOLDER = "places";

    static final String COVERS_FOLDER = "music-covers";
    static final String LYRICS_FOLDER = "lyrics";
    static final String ARTISTS_FOLDER = "artists";

    /** A track's lyrics, timed where known; "looking" while they are first looked up. */
    private void handleLyrics(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Map<String, String> query = query(exchange);
        Optional<Location> location = library.resolve(query.getOrDefault("path", ""));
        if (location.isEmpty() || !MusicFiles.isAudioFileName(location.get().name())
                || !Files.isRegularFile(location.get().path())) {
            respondJson(exchange, 404, error("There is no such track"));
            return;
        }
        if (lyrics.isEmpty()) {
            respondJson(exchange, 200, new JsonObject(Map.of("looking", new JsonBoolean(false))));
            return;
        }
        Path file = location.get().path();
        double duration = 0;
        try {
            duration = Double.parseDouble(query.getOrDefault("duration", "0"));
        } catch (NumberFormatException ignored) {
            // Not known, then.
        }
        long size = Files.size(file);
        long modified = Files.getLastModifiedTime(file).toMillis();
        List<String> folders = foldersBelowRoot(location.get().relative());
        folders.removeLast();
        MusicLyrics.Lyrics found = lyrics.get().lyrics(file + "|" + size + "|" + modified,
                () -> MusicIdentity.track(file, folders), duration);
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("looking", new JsonBoolean(found.looking()));
        body.put("instrumental", new JsonBoolean(found.instrumental()));
        List<JsonValue> lines = new ArrayList<>();
        for (MusicLyrics.Line line : found.synced()) {
            lines.add(new JsonObject(Map.of("t", new JsonNumber(line.seconds()), "text", new JsonString(line.text()))));
        }
        body.put("synced", new JsonArray(lines));
        found.plain().ifPresent(plain -> body.put("plain", new JsonString(plain)));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /** The names along a library path, the root's own left out. */
    private static List<String> foldersBelowRoot(String relative) {
        List<String> names = new ArrayList<>(List.of(relative.split("/")));
        if (!names.isEmpty()) {
            names.removeFirst();
        }
        return names;
    }

    /** What to look up for a music folder without a picture: its album, or the artist it is named after. */
    private Optional<MusicCovers.Query> coverQuery(Location location, Listing listing) {
        List<String> folders = foldersBelowRoot(location.relative());
        if (!listing.tracks().isEmpty()) {
            Optional<Path> first = listing.tracks().stream().map(track -> location.path().resolve(track.name()))
                    .filter(file -> AUDIO_WITH_TAGS.contains(VideoFiles.extensionOf(file.getFileName().toString())
                            .toLowerCase(Locale.ROOT)))
                    .findFirst();
            return MusicIdentity.album(folders, first)
                    .map(album -> new MusicCovers.AlbumQuery(album.artist(), album.album()));
        }
        return MusicIdentity.artist(folders).map(MusicCovers.ArtistQuery::new);
    }

    private static final Set<String> AUDIO_WITH_TAGS = Set.of("mp3", "flac");

    /** How deep, and how many, "play everything in here" goes. */
    private static final int TRACKS_DEPTH = 8;
    private static final int MOST_TRACKS = 20_000;

    /** Every track below a folder of a music root, in the order the listings show them. */
    private void handleTracks(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Optional<Location> location = library.resolve(query(exchange).getOrDefault("path", ""));
        if (location.isEmpty() || !Files.isDirectory(location.get().path())) {
            respondJson(exchange, 404, error("There is no such folder"));
            return;
        }
        String base = location.get().relative();
        List<JsonValue> items = new ArrayList<>();
        for (String track : MusicFiles.below(location.get().path(), TRACKS_DEPTH, MOST_TRACKS, settings::isHidden)) {
            items.add(trackItem(base.isEmpty() ? track : base + "/" + track));
        }
        respondJson(exchange, 200, new JsonObject(Map.of("tracks", new JsonArray(items))));
    }

    /** A track for the page to play: its path, its title, its folder and that folder's picture. */
    private JsonObject trackItem(String path) {
        int slash = path.lastIndexOf('/');
        String folder = slash > 0 ? path.substring(0, slash) : "";
        Map<String, JsonValue> item = new LinkedHashMap<>();
        item.put("path", new JsonString(path));
        item.put("title", new JsonString(MusicFiles.title(path.substring(slash + 1), folderNames(folder))));
        item.put("folder", new JsonString(folder));
        item.put("art", new JsonString("/art?path=" + encode(folder)));
        return new JsonObject(item);
    }

    /**
     * A playlist made from words in any language, from a music root:
     * {@code q} the words, {@code path} the root. While the root's tracks are
     * first looked through, 503, to be asked again.
     */
    private void handlePlaylist(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Map<String, String> query = query(exchange);
        String words = query.getOrDefault("q", "").strip();
        Optional<String> topicTitle = Optional.ofNullable(query.get("topic")).map(String::strip)
                .filter(title -> !title.isEmpty());
        Optional<Location> root = library.resolve(query.getOrDefault("path", ""));
        if (words.isEmpty() && topicTitle.isEmpty() || root.isEmpty() || library.rootOf(root.get().relative()).map(MediaRoot::type)
                .filter(MediaRootType.MUSIC::equals).isEmpty()) {
            respondJson(exchange, 400, error("Say what to play, from a music root"));
            return;
        }
        Path folder = root.get().path().toAbsolutePath().normalize();
        Optional<MoodTopics.MusicTopic> topic = topicTitle.flatMap(topics::music)
                .filter(found -> soundtrackFolder.filter(folder::equals).isPresent());
        if (topicTitle.isPresent() && topic.isEmpty()) {
            respondJson(exchange, 404, error("That playlist is no longer offered"));
            return;
        }
        String asked = topic.map(MoodTopics.MusicTopic::title).orElse(words);
        String job = query.getOrDefault("job", "");
        long began = System.nanoTime();
        // The slideshows' music, where it is this root, is already looked through and labelled.
        boolean labelledHere = soundtrackFolder.filter(folder::equals).isPresent();
        Soundtrack.Tracks tracks = labelledHere ? soundtrack.tracks()
                : musicTracks.computeIfAbsent(folder, path -> new Soundtrack(Optional.of(path), Clock.systemUTC()))
                        .tracks();
        if (!tracks.complete()) {
            progress.at(job, "scanning", tracks.tracks().size(), 0);
            respondJson(exchange, 503, error("Still looking through the music; ask again shortly"));
            return;
        }
        if (labelledHere) {
            smartSoundtrack.ifPresent(smart -> smart.label(folder, tracks.tracks()));
        }
        progress.at(job, "choosing");
        String base = root.get().relative();
        Map<String, List<String>> given = givenToAlbums(base, tracks.tracks());
        // A topic's albums were chosen ahead of time; only their tracks are shuffled.
        MusicPlaylist.Playlist playlist = topic.isPresent()
                ? playlists.play(new MusicPlaylist.Choice(topic.get().albums(), topic.get().title(), true),
                        tracks.tracks())
                : playlists.make(words, tracks.tracks(),
                        album -> smartSoundtrack.flatMap(smart -> smart.labelOf(folder, album)),
                        album -> given.getOrDefault(album, List.of()));
        List<JsonValue> items = new ArrayList<>();
        for (String track : playlist.tracks()) {
            items.add(trackItem(base.isEmpty() ? track : base + "/" + track));
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("title", new JsonString(playlist.title()));
        body.put("tracks", new JsonArray(items));
        if (!playlist.chosenByModel()) {
            // Said so the page need not claim nothing suits when the model could not be asked.
            body.put("modelUnavailable", new JsonBoolean(true));
        }
        // Asked for as a mix: one stream, each track running into the next.
        if (query.containsKey("mix") && !playlist.tracks().isEmpty()) {
            List<MusicMix.Track> tracksToMix = playlist.tracks().stream()
                    .map(track -> new MusicMix.Track(base.isEmpty() ? track : base + "/" + track, folder.resolve(track)))
                    .toList();
            mixes.start(tracksToMix, track -> trackMood(track.file()),
                    (done, total) -> progress.at(job, "tempos", done, total))
                    .ifPresent(id -> body.put("mix", new JsonString(id)));
        }
        mixed(body);
        progress.at(job, "done");
        long took = (System.nanoTime() - began) / 1_000_000;
        LOG.info(() -> "Playlist for \"" + asked + "\": " + playlist.tracks().size() + " tracks"
                + (playlist.chosenByModel() ? "" : ", the model not answering")
                + (body.containsKey("mix") ? ", mixed" : "") + ", in " + took + " ms");
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * What cannot be done for want of ffmpeg, and why there is none, said to
     * the page while there is none; empty once it is at hand.
     */
    private Optional<String> withoutFfmpeg(String cannot) {
        if (tools.flatMap(ConversionTools::ffmpeg).isPresent()) {
            return Optional.empty();
        }
        String problem = tools.map(ConversionTools::problem).filter(text -> !text.isEmpty())
                .orElse("ffmpeg is not set up");
        return Optional.of(cannot + ": " + problem + ".");
    }

    /** Starts looking up the covers of a playlist's mix, where it was mixed. */
    private void mixed(Map<String, JsonValue> body) {
        if (body.get("mix") instanceof JsonString id) {
            lookUpCovers(id.value());
        }
    }

    /**
     * Starts looking up the covers of every album in a mix, in the
     * background: they are mostly albums not opened before, whose covers are
     * otherwise first looked for when their track is already playing.
     */
    private void lookUpCovers(String id) {
        mixes.mix(id).ifPresent(mix -> Thread.ofVirtual().name("mix-covers").start(() -> {
            Set<String> albums = new LinkedHashSet<>();
            for (MusicMix.Part part : mix.parts()) {
                String path = part.track().path();
                int slash = path.lastIndexOf('/');
                if (slash > 0) {
                    albums.add(path.substring(0, slash));
                }
            }
            for (String album : albums) {
                Optional<Location> location = library.resolve(album);
                // Empty while the folder is still being read: asked again shortly.
                for (int tries = 0; location.isPresent() && tries < 10 && artwork(location.get()).isEmpty(); tries++) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }));
    }

    /** How far a long request has got: {@code id} the page gave it. */
    private void handleProgressOf(HttpExchange exchange) throws IOException {
        Optional<Progress.Step> step = progress.of(query(exchange).getOrDefault("id", ""));
        if (step.isEmpty()) {
            respondJson(exchange, 404, error("Not known"));
            return;
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("stage", new JsonString(step.get().stage()));
        body.put("done", new JsonNumber(step.get().done()));
        body.put("total", new JsonNumber(step.get().total()));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * What a track is like, for a mix: its own moods and energy where the
     * model gave it some; else its album's, the energy put together with its
     * sound as measured, a rougher guide (a quietly mastered record measures
     * quiet, a busy drum busy) used only until the track has its own.
     */
    private Optional<SmartSoundtrack.Mood> trackMood(Path track) {
        Optional<SmartSoundtrack.Mood> album = albumMood(track);
        Optional<TrackMoods.Label> own = trackMoods.flatMap(labels -> labels.of(track));
        // Moods given by hand, to the track or its folders, outweigh any guessed.
        List<String> givenMoods = manualLabels.isEmpty() ? List.of()
                : clientPath(track, MediaRootType.MUSIC).map(manualLabels::all).orElse(List.of()).stream()
                        .filter(SmartSoundtrack.MOODS::contains).limit(3).toList();
        List<Integer> energies = new ArrayList<>();
        if (own.isPresent()) {
            energies.add(own.get().energy());
        } else {
            tempos.energy(track).ifPresent(energies::add);
            album.ifPresent(mood -> energies.add(mood.energy()));
        }
        if (energies.isEmpty() && givenMoods.isEmpty()) {
            return Optional.empty();
        }
        int energy = (int) Math.round(energies.stream().mapToInt(Integer::intValue).average().orElse(3));
        List<String> moods = !givenMoods.isEmpty() ? givenMoods : own.map(TrackMoods.Label::moods)
                .or(() -> album.map(SmartSoundtrack.Mood::moods)).orElse(List.of());
        return Optional.of(new SmartSoundtrack.Mood(moods, energy));
    }

    /** What a track's album was labelled with, where it is in the slideshows' music folder. */
    private Optional<SmartSoundtrack.Mood> albumMood(Path track) {
        Path parent = track.toAbsolutePath().normalize().getParent();
        return parent == null ? Optional.empty() : folderMood(parent);
    }

    /** What an album's folder was labelled with, where it is in the slideshows' music folder. */
    private Optional<SmartSoundtrack.Mood> folderMood(Path folder) {
        if (smartSoundtrack.isEmpty() || soundtrackFolder.isEmpty()) {
            return Optional.empty();
        }
        Path base = soundtrackFolder.get();
        Path album = folder.toAbsolutePath().normalize();
        if (!album.startsWith(base) || album.equals(base)) {
            return Optional.empty();
        }
        return smartSoundtrack.get().labelOf(base, base.relativize(album).toString().replace('\\', '/'));
    }

    // -- the details beside a music folder or track ---------------------------------------

    /** Tracks listed one by one in an album's details. */
    private static final int DETAILED_TRACKS = 60;

    /** Tracks whose tags are read for an album's genres. */
    private static final int TAGGED_TRACKS = 4;

    private static final Pattern FOLDER_YEAR = Pattern.compile("(?<!\\d)((?:19|20)\\d{2})(?!\\d)");

    /**
     * All that is known about a music folder or track, for the pane beside
     * the list: for a folder, what its files say (artist, album, year,
     * genres, tracks) and what the model made of it and of each track; for a
     * track, what the model and the measuring made of it. Nothing is asked
     * of the model, nor measured, for it.
     */
    private void handleMusicDetails(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Optional<Location> location = library.resolve(query(exchange).getOrDefault("path", ""));
        boolean music = location.flatMap(found -> library.rootOf(found.relative())).map(MediaRoot::type)
                .filter(MediaRootType.MUSIC::equals).isPresent();
        if (location.isEmpty() || !music || !Files.exists(location.get().path())) {
            respondJson(exchange, 404, error("There is no such music"));
            return;
        }
        Path path = location.get().path();
        String clientPath = location.get().relative();
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("labels", strings(manualLabels.all(clientPath)));
        if (Files.isDirectory(path)) {
            body.put("kind", new JsonString("album"));
            albumDetails(path, clientPath, body);
        } else {
            body.put("kind", new JsonString("track"));
            trackDetails(path).forEach(body::put);
            albumMood(path).ifPresent(mood -> body.put("album", moodJson(mood)));
            trackMood(path).ifPresent(mood -> body.put("mixedAs", moodJson(mood)));
        }
        respondJson(exchange, 200, new JsonObject(body));
    }

    private void albumDetails(Path folder, String clientPath, Map<String, JsonValue> body) {
        List<String> tracks = MusicFiles.below(folder, TRACKS_DEPTH, MOST_TRACKS, settings::isHidden);
        List<String> folders = new ArrayList<>(List.of(clientPath.split("/")));
        if (!folders.isEmpty()) {
            folders.removeFirst();
        }
        Optional<Path> first = tracks.isEmpty() ? Optional.empty() : Optional.of(folder.resolve(tracks.getFirst()));
        MusicIdentity.album(folders, first).ifPresent(album -> {
            body.put("artist", new JsonString(album.artist()));
            body.put("title", new JsonString(album.album()));
        });
        Matcher year = FOLDER_YEAR.matcher(folder.getFileName() == null ? "" : folder.getFileName().toString());
        if (year.find()) {
            body.put("year", new JsonString(year.group(1)));
        }
        Set<String> genres = new LinkedHashSet<>();
        for (String track : tracks.subList(0, Math.min(TAGGED_TRACKS, tracks.size()))) {
            AudioTags.read(folder.resolve(track)).genre().filter(genre -> !genre.isBlank()).ifPresent(genres::add);
        }
        body.put("genres", strings(List.copyOf(genres)));
        long bytes = 0;
        for (String track : tracks) {
            try {
                bytes += Files.size(folder.resolve(track));
            } catch (IOException e) {
                // A file gone since: left out of the sum.
            }
        }
        body.put("tracks", new JsonNumber(tracks.size()));
        body.put("size", new JsonNumber(bytes));
        folderMood(folder).ifPresent(mood -> body.put("mood", moodJson(mood)));
        // An artist's folder, or one of several discs: the albums below, each as the model labelled it.
        List<JsonValue> albums = new ArrayList<>();
        for (String album : SmartSoundtrack.albums(tracks).keySet()) {
            if (album.isEmpty() || albums.size() >= DETAILED_TRACKS) {
                continue;
            }
            Map<String, JsonValue> found = new LinkedHashMap<>();
            found.put("name", new JsonString(album));
            folderMood(folder.resolve(album)).ifPresent(mood -> found.put("mood", moodJson(mood)));
            albums.add(new JsonObject(found));
        }
        body.put("albums", new JsonArray(albums));
        // An artist's own folder, its albums in folders below: who the artist is.
        boolean artistsFolder = !albums.isEmpty() && tracks.stream().noneMatch(track -> track.indexOf('/') < 0);
        if (artistsFolder && artists.isPresent()) {
            Optional<String> artist = MusicIdentity.artist(folders)
                    .or(() -> Optional.ofNullable(folder.getFileName()).map(Path::toString));
            artist.ifPresent(name -> {
                body.put("kind", new JsonString("artist"));
                body.put("artist", new JsonString(name));
                body.remove("title");
                ArtistInfo.Artist known = artists.get().artist(name);
                Map<String, JsonValue> about = new LinkedHashMap<>();
                about.put("looking", new JsonBoolean(known.looking()));
                if (known.found()) {
                    about.put("title", new JsonString(known.title()));
                    about.put("description", new JsonString(known.description()));
                    about.put("opening", new JsonString(known.opening()));
                    about.put("facts", strings(known.facts()));
                    about.put("url", new JsonString(known.url()));
                }
                body.put("about", new JsonObject(about));
            });
        }
        List<JsonValue> each = new ArrayList<>();
        int labelled = 0;
        for (String track : tracks) {
            Path file = folder.resolve(track);
            Map<String, JsonValue> details = trackDetails(file);
            if (details.containsKey("own")) {
                labelled++;
            }
            if (each.size() < DETAILED_TRACKS) {
                details.put("title", new JsonString(MusicFiles.title(file.getFileName().toString())));
                each.add(new JsonObject(details));
            }
        }
        body.put("labelledTracks", new JsonNumber(labelled));
        body.put("each", new JsonArray(each));
    }

    /** What the model and the measuring made of one track, as far as it was done. */
    private Map<String, JsonValue> trackDetails(Path track) {
        Map<String, JsonValue> details = new LinkedHashMap<>();
        trackMoods.flatMap(labels -> labels.of(track)).ifPresent(label -> {
            Map<String, JsonValue> own = new LinkedHashMap<>();
            own.put("moods", strings(label.moods()));
            own.put("energy", new JsonNumber(label.energy()));
            details.put("own", new JsonObject(own));
        });
        tempos.known(track).filter(tempo -> tempo > 0)
                .ifPresent(tempo -> details.put("tempo", new JsonNumber(Math.round(tempo))));
        tempos.sound(track).ifPresent(sound -> {
            if (Double.isFinite(sound.loudness()) && sound.loudness() < 0) {
                details.put("loudness", new JsonNumber(Math.round(sound.loudness() * 10) / 10.0));
            }
        });
        tempos.energy(track).ifPresent(energy -> details.put("measuredEnergy", new JsonNumber(energy)));
        return details;
    }

    private static JsonObject moodJson(SmartSoundtrack.Mood mood) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("moods", strings(mood.moods()));
        members.put("energy", new JsonNumber(mood.energy()));
        if (!mood.genres().isEmpty()) {
            members.put("genres", strings(mood.genres()));
        }
        if (!mood.decade().isBlank()) {
            members.put("decade", new JsonString(mood.decade()));
        }
        if (!mood.language().isBlank()) {
            members.put("language", new JsonString(mood.language()));
        }
        if (!mood.occasions().isEmpty()) {
            members.put("occasions", strings(mood.occasions()));
        }
        return new JsonObject(members);
    }

    /**
     * Every track in a music folder and the folders inside, mixed as a DJ
     * would: {@code path} the folder. Its id, the tracks and a title.
     */
    private void handleFolderMix(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Optional<Location> location = library.resolve(query(exchange).getOrDefault("path", ""));
        if (location.isEmpty() || !Files.isDirectory(location.get().path())) {
            respondJson(exchange, 404, error("There is no such folder"));
            return;
        }
        String job = query(exchange).getOrDefault("job", "");
        long began = System.nanoTime();
        progress.at(job, "listing");
        String base = location.get().relative();
        List<MusicMix.Track> tracks = new ArrayList<>();
        for (String track : MusicFiles.below(location.get().path(), TRACKS_DEPTH, MOST_TRACKS, settings::isHidden)) {
            tracks.add(new MusicMix.Track(base.isEmpty() ? track : base + "/" + track, location.get().path().resolve(track)));
        }
        Optional<String> id = mixes.start(tracks, track -> trackMood(track.file()),
                (done, total) -> progress.at(job, "tempos", done, total));
        id.ifPresent(made -> lookUpCovers(made));
        progress.at(job, "done");
        long took = (System.nanoTime() - began) / 1_000_000;
        LOG.info(() -> "Mix of " + location.get().relative() + ": " + (id.isPresent() ? "made" : "nothing to mix")
                + ", in " + took + " ms");
        if (id.isEmpty()) {
            respondJson(exchange, 404, error("There is no music here to mix"));
            return;
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("mix", new JsonString(id.get()));
        body.put("title", new JsonString(location.get().name()));
        body.put("tracks", new JsonArray(mixes.mix(id.get()).orElseThrow().parts().stream()
                .<JsonValue>map(part -> trackItem(part.track().path())).toList()));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * A mix: {@code /mix/ID/index.m3u8} its stream, growing as it is made;
     * {@code /mix/ID/parts} which track plays when; {@code /mix/ID/p0_000.ts} its segments.
     */
    private void handleMix(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondText(exchange, 405, "Method not allowed");
            return;
        }
        String[] names = exchange.getRequestURI().getPath().substring("/mix/".length()).split("/");
        Optional<MusicMix.Mix> mix = names.length == 2 ? mixes.mix(names[0]) : Optional.empty();
        if (mix.isEmpty()) {
            respondText(exchange, 404, "Not found");
            return;
        }
        switch (names[1]) {
            case "index.m3u8" -> {
                exchange.getResponseHeaders().set("Cache-Control", "no-cache");
                respond(exchange, 200, "application/vnd.apple.mpegurl",
                        mix.get().playlist().getBytes(StandardCharsets.UTF_8));
            }
            case "parts" -> {
                List<JsonValue> parts = new ArrayList<>();
                for (MusicMix.Part part : mix.get().parts()) {
                    Map<String, JsonValue> item = new LinkedHashMap<>();
                    item.put("start", new JsonNumber(part.start()));
                    item.put("offset", new JsonNumber(part.offset()));
                    item.put("length", new JsonNumber(part.length()));
                    part.tempo().ifPresent(bpm -> item.put("bpm", new JsonNumber(bpm)));
                    item.put("track", trackItem(part.track().path()));
                    parts.add(new JsonObject(item));
                }
                Map<String, JsonValue> body = new LinkedHashMap<>();
                body.put("parts", new JsonArray(parts));
                body.put("complete", new JsonBoolean(true));
                respondJson(exchange, 200, new JsonObject(body));
            }
            default -> {
                Optional<Path> segment = mix.get().segment(names[1]);
                if (segment.isEmpty()) {
                    respondText(exchange, 404, "Not found");
                    return;
                }
                sendFile(exchange, segment.get(), "max-age=3600");
            }
        }
    }

    /** The slideshows' music: every track in the soundtrack folder, for the page to shuffle. */
    private void handleSoundtrackList(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Soundtrack.Tracks tracks = soundtrack.tracks();
        List<String> played = tracks.tracks();
        boolean complete = tracks.complete();
        Map<String, JsonValue> body = new LinkedHashMap<>();
        if (smartSoundtrack.isPresent() && complete && !played.isEmpty()) {
            smartSoundtrack.get().label(soundtrackFolder.orElseThrow(), played);
        }
        played = slideshowTracks(played);
        if (smartSoundtrack.isPresent() && complete && !played.isEmpty()) {
            SmartSoundtrack smart = smartSoundtrack.get();
            Optional<Location> slideshow = Optional.ofNullable(query(exchange).get("for")).flatMap(library::resolve);
            if (slideshow.isPresent()) {
                List<String> all = played;
                SmartSoundtrack.Choice choice = smart.choose(slideshow.get().relative(), soundtrackFolder.orElseThrow(),
                        all, () -> photographs(slideshow.get()), settings.music().slideshowEnergy());
                played = choice.tracks();
                complete = !choice.choosing();
                choice.mood().ifPresent(mood -> {
                    body.put("mood", new JsonString(mood.text()));
                    body.put("energy", new JsonNumber(mood.energy()));
                });
            }
        }
        List<JsonValue> items = new ArrayList<>();
        for (String track : played) {
            items.add(new JsonString(track));
        }
        body.put("tracks", new JsonArray(items));
        body.put("complete", new JsonBoolean(complete));
        // Asked for as a mix, once the music is chosen: one stream, each track running into the next.
        if (query(exchange).containsKey("mix") && complete && !played.isEmpty()) {
            List<MusicMix.Track> toMix = slideshowMix(played);
            mixes.start(toMix, track -> trackMood(track.file()), (done, total) -> { })
                    .flatMap(mixes::mix)
                    .ifPresent(mix -> {
                        body.put("mix", new JsonString(mix.id));
                        List<JsonValue> parts = new ArrayList<>();
                        for (MusicMix.Part part : mix.parts()) {
                            Map<String, JsonValue> item = new LinkedHashMap<>();
                            item.put("start", new JsonNumber(part.start()));
                            item.put("track", new JsonString(part.track().path()));
                            parts.add(new JsonObject(item));
                        }
                        body.put("parts", new JsonArray(parts));
                    });
        }
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * The soundtrack's tracks that may play behind a slideshow: soft enough,
     * by the track's own label or else its album's, and not by an artist or in
     * a genre the settings skip.
     */
    private List<String> slideshowTracks(List<String> tracks) {
        if (soundtrackFolder.isEmpty() || tracks.isEmpty()) {
            return tracks;
        }
        Path base = soundtrackFolder.get();
        return SlideshowMusic.suiting(tracks, track -> {
            Path file = base.resolve(track.replace('\\', '/')).normalize();
            Optional<SmartSoundtrack.Mood> album = albumMood(file);
            Optional<Integer> energy = trackMoods.flatMap(labels -> labels.of(file)).map(TrackMoods.Label::energy)
                    .or(() -> album.map(SmartSoundtrack.Mood::energy));
            return new SlideshowMusic.Known(energy, album.map(SmartSoundtrack.Mood::genres).orElse(List.of()));
        }, settings.music().slideshowEnergy(), settings.music().slideshowSkip());
    }

    /** Most tracks in a slideshow's mix, and most of them whose tempo is still to be read. */
    private static final int SLIDESHOW_MIX = 30;
    private static final int SLIDESHOW_MIX_UNKNOWN = 8;

    /**
     * The tracks of a slideshow's mix, from those chosen for it: those whose
     * tempo is known first, so that it starts at once, and only a few still
     * to be read, the background pass reading the rest in time.
     */
    private List<MusicMix.Track> slideshowMix(List<String> chosen) {
        List<String> order = new ArrayList<>(chosen);
        Collections.shuffle(order);
        List<MusicMix.Track> known = new ArrayList<>();
        List<MusicMix.Track> unknown = new ArrayList<>();
        for (String track : order) {
            if (known.size() >= SLIDESHOW_MIX) {
                break;
            }
            Optional<Path> file = soundtrack.file(track);
            if (file.isEmpty()) {
                continue;
            }
            MusicMix.Track item = new MusicMix.Track(track, file.get());
            if (tempos.known(file.get()).isPresent()) {
                known.add(item);
            } else if (unknown.size() < SLIDESHOW_MIX_UNKNOWN) {
                unknown.add(item);
            }
        }
        List<MusicMix.Track> tracks = new ArrayList<>(known);
        for (MusicMix.Track item : unknown) {
            if (tracks.size() < SLIDESHOW_MIX) {
                tracks.add(item);
            }
        }
        return tracks;
    }

    /** One of the soundtrack's tracks, in parts as the player asks. */
    private void handleSoundtrack(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondText(exchange, 405, "Method not allowed");
            return;
        }
        Optional<Path> file = soundtrack.file(query(exchange).get("track"));
        if (file.isEmpty()) {
            respondText(exchange, 404, "Not found");
            return;
        }
        sendFile(exchange, file.get(), "max-age=3600");
    }

    /** What is shown beside a photograph: when and where it was taken, and a line about it. */
    private void handlePhotoInfo(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Optional<Location> location = library.resolve(query(exchange).getOrDefault("path", ""));
        Optional<Photos.About> about = location.flatMap(found -> photos.about(found.path()));
        if (about.isEmpty()) {
            respondJson(exchange, 404, error("There is no such photograph"));
            return;
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("taken", new JsonNumber(about.get().taken()));
        about.get().place().or(() -> folderPlace(location.get().path()))
                .ifPresent(place -> body.put("place", new JsonString(place)));
        about.get().description().ifPresent(line -> body.put("description", new JsonString(line)));
        body.put("describing", new JsonBoolean(about.get().describing()));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * Everything known about a photograph, for the pane beside the list: what
     * its camera wrote, where and when, what the model saw in it, the labels
     * given it by hand. Nothing is asked of the model for it.
     */
    private void handlePhotoDetails(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Optional<Location> location = library.resolve(query(exchange).getOrDefault("path", ""));
        Optional<Photos.Details> details = location.flatMap(found -> photos.details(found.path()));
        if (details.isEmpty()) {
            respondJson(exchange, 404, error("There is no such photograph"));
            return;
        }
        Photos.Details found = details.get();
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("taken", new JsonNumber(found.about().taken()));
        found.about().place().or(() -> folderPlace(location.get().path()).map(place -> place + " (from its folder)"))
                .ifPresent(place -> body.put("place", new JsonString(place)));
        found.about().description().ifPresent(line -> body.put("description", new JsonString(line)));
        found.label().ifPresent(label -> {
            Map<String, JsonValue> seen = new LinkedHashMap<>();
            if (!label.description().isBlank()) {
                seen.put("description", new JsonString(label.description()));
            }
            seen.put("tags", strings(label.tags()));
            seen.put("people", new JsonNumber(label.people()));
            body.put("label", new JsonObject(seen));
        });
        body.put("labels", strings(manualLabels.all(location.get().relative())));
        body.put("turned", new JsonNumber(found.turn()));
        List<JsonValue> camera = new ArrayList<>();
        for (ExifDetails.Fact fact : found.camera()) {
            camera.add(new JsonObject(Map.of("name", new JsonString(fact.name()), "value", new JsonString(fact.value()))));
        }
        body.put("camera", new JsonArray(camera));
        body.put("size", new JsonNumber(found.size()));
        body.put("modified", new JsonNumber(found.modified()));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /** The photographs below a folder, for a slideshow: a page of them from a place on. */
    private void handlePhotos(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Map<String, String> query = query(exchange);
        Optional<Location> location = library.resolve(query.getOrDefault("path", ""));
        if (location.isEmpty()) {
            respondJson(exchange, 404, error("There is no such folder"));
            return;
        }
        Photos.Page page = photos.page(location.get().path(), number(query.get("from")).orElse(0), PHOTOS_AT_ONCE);
        String base = location.get().relative();
        List<JsonValue> items = new ArrayList<>();
        for (String photo : page.photos()) {
            items.add(new JsonString(base.isEmpty() ? photo : base + "/" + photo));
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("photos", new JsonArray(items));
        body.put("next", new JsonNumber(page.next()));
        body.put("complete", new JsonBoolean(page.complete()));
        body.put("found", new JsonNumber(page.found()));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * Photographs found by what they show, a page at a time as a slideshow's:
     * {@code q} the words, in any language, or {@code topic} a ready-made
     * slideshow's title; {@code from} where the page starts. A topic's are
     * shuffled when {@code order} is given: every page of one slideshow names
     * the same, so its pages follow on from each other.
     */
    private void handlePhotoSearch(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Map<String, String> query = query(exchange);
        String words = query.getOrDefault("q", "").strip();
        String topicTitle = query.getOrDefault("topic", "").strip();
        if (words.isEmpty() && topicTitle.isEmpty()) {
            respondJson(exchange, 400, error("Say what to look for"));
            return;
        }
        Optional<MoodTopics.PhotoTopic> topic = topicTitle.isEmpty() ? Optional.empty() : topics.photos(topicTitle);
        if (!topicTitle.isEmpty() && topic.isEmpty()) {
            respondJson(exchange, 404, error("That slideshow is no longer offered"));
            return;
        }
        // A topic's filter was made ahead of time: no model to wait for.
        Optional<Integer> order = topic.isPresent() ? number(query.get("order")) : Optional.empty();
        List<Path> found = topic.map(chosen -> photoSearch.find("\u0000topic " + chosen.title() + " "
                + chosen.filter().hashCode(), chosen.filter(), Integer.MAX_VALUE)).orElseGet(() -> photoSearch.find(words));
        if (order.isPresent()) {
            found = shuffled(found, order.get());
        } else if (topic.isPresent()) {
            found = found.subList(0, Math.min(found.size(), PhotoSearch.MOST));
        }
        int from = Math.clamp(number(query.get("from")).orElse(0), 0, found.size());
        int to = Math.min(found.size(), from + PHOTOS_AT_ONCE);
        List<JsonValue> items = new ArrayList<>();
        for (Path photo : found.subList(from, to)) {
            clientPath(photo).ifPresent(path -> items.add(new JsonString(path)));
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("photos", new JsonArray(items));
        body.put("next", new JsonNumber(to));
        body.put("complete", new JsonBoolean(to >= found.size()));
        body.put("found", new JsonNumber(found.size()));
        body.put("labelled", new JsonNumber(photos.labelledCount()));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /** The photographs in an order of their own, the same for the same order. */
    static List<Path> shuffled(List<Path> photos, long order) {
        List<Path> mixed = new ArrayList<>(photos);
        Collections.shuffle(mixed, new Random(order));
        return mixed;
    }

    /** A file's path as the page names it: its photo root's name, then the folders inside. */
    private Optional<String> clientPath(Path file) {
        return clientPath(file, MediaRootType.PHOTOS);
    }

    /** A file's path as the page knows it, where it is in a media root of the type. */
    private Optional<String> clientPath(Path file, MediaRootType type) {
        for (MediaRoot root : library.roots()) {
            if (root.type() == type && file.startsWith(root.path())) {
                StringBuilder path = new StringBuilder(root.displayName());
                for (Path name : root.path().relativize(file)) {
                    path.append('/').append(name);
                }
                return Optional.of(path.toString());
            }
        }
        return Optional.empty();
    }

    private static Optional<Integer> number(String text) {
        if (text == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Integer.parseInt(text.trim()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** A film's running time as ffprobe reads it from the header, when ffmpeg is at hand. */
    private Optional<Duration> durationOf(Path video) {
        return tools.flatMap(available -> {
            try {
                return available.probe(video).duration();
            } catch (IOException e) {
                return Optional.empty();
            }
        });
    }

    public void start() {
        server.start();
        labeller.ifPresent(PhotoLabeller::start);
        if (soundtrack.configured()) {
            tempoPass.start();
        }
        trackMoods.ifPresent(TrackMoods::start);
        topics.start();
        folderPlaces.start();
        LOG.log(Level.INFO, () -> "Television server listening on " + server.getAddress());
    }

    /** The port actually bound, which matters when 0 was asked for. */
    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        labeller.ifPresent(PhotoLabeller::stop);
        tempoPass.stop();
        trackMoods.ifPresent(TrackMoods::stop);
        topics.stop();
        folderPlaces.stop();
        Shutdown.now(executor);
        conversions.close();
        tools.ifPresent(ConversionTools::close);
        listings.close();
        facts.close();
        scraping.close();
        photos.close();
    }

    // -- the page ------------------------------------------------------------------

    private void handlePage(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        Pages.Answer answer = Pages.of(path, exchange.getRequestHeaders().getFirst("User-Agent"));
        if (answer instanceof Pages.Missing) {
            respond(exchange, 404, "text/html; charset=utf-8", NOT_FOUND_PAGE);
            return;
        }
        if (!isRead(exchange)) {
            respondText(exchange, 405, "Method not allowed");
            return;
        }
        // Which page answers depends on the browser: not to be kept by one for another.
        exchange.getResponseHeaders().set("Vary", "User-Agent");
        if (answer instanceof Pages.Redirect(String location)) {
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.getResponseHeaders().set("Location", location);
            respond(exchange, 302, "text/plain; charset=utf-8", new byte[0]);
            return;
        }
        String file = ((Pages.File) answer).resource();
        try (InputStream stream = TvServer.class.getResourceAsStream(Pages.RESOURCES + file)) {
            if (stream == null) {
                respondText(exchange, 404, "Not found");
                return;
            }
            // Never cached: the page is tiny, and a television's browser has
            // no reload button to get a newer one with.
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            respond(exchange, 200, contentType(file), stream.readAllBytes());
        }
    }

    // -- listing -------------------------------------------------------------------

    private void handleList(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        String path = query(exchange).getOrDefault("path", "");
        if (library.topIsVirtual() && path.replace("/", "").isEmpty()) {
            respondJson(exchange, 200, listRoots());
            return;
        }
        if (path.equals(PICKS) && dailyPick.isPresent()) {
            respondJson(exchange, 200, listPicks(dailyPick.get().today()));
            return;
        }
        int radio = path.indexOf("/" + RADIO);
        if (radio > 0 && radioOn) {
            Optional<JsonObject> found = library.resolve(path.substring(0, radio))
                    .flatMap(within -> listRadio(within, path.substring(radio + 1 + RADIO.length())));
            if (found.isEmpty()) {
                respondJson(exchange, 404, error("There is no such folder"));
            } else {
                respondJson(exchange, 200, found.get());
            }
            return;
        }
        if (path.endsWith("/" + MOODS)) {
            Optional<JsonObject> moods = library.resolve(path.substring(0, path.length() - MOODS.length() - 1))
                    .flatMap(this::listMoods);
            if (moods.isEmpty()) {
                respondJson(exchange, 404, error("There is no such folder"));
            } else {
                respondJson(exchange, 200, moods.get());
            }
            return;
        }
        Optional<Location> location = library.resolve(path);
        if (location.isEmpty()) {
            respondJson(exchange, 404, error("There is no such folder"));
            return;
        }
        respondJson(exchange, 200, listFolder(location.get()));
    }

    /**
     * The name of the folder, in a folder offering ready-made topics, that
     * holds them: no folder on disk can be called so, as a path's names
     * never hold a colon.
     */
    static final String MOODS = ":moods";

    /** The folder, in a music root, of its radio stations: a name no folder on disk can have. */
    static final String RADIO = ":radio";
    /** Inside it, the folder of the stations found for some words: ":find:" and the words. */
    static final String FIND = ":find:";
    /** Inside it, the folder of the stations kept, always there and first. */
    static final String FAVORITES = ":favorites";
    /** Inside it, the ready-made lists: the stations listened to most, and those of a genre or a language. */
    static final String POPULAR = ":popular";
    static final String GENRE = ":genre:";
    static final String LANGUAGE = ":language:";
    /** Inside it, the stations for music like some artists or albums: ":like:" and their names. */
    static final String LIKE = ":like:";

    /** The row that opens the radio stations. */
    private JsonObject radioRow(Location root) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("type", new JsonString("radio"));
        members.put("name", new JsonString(RADIO));
        members.put("title", new JsonString("Radio"));
        members.put("path", new JsonString(Library.child(root.relative(), RADIO)));
        members.put("count", new JsonNumber(stations.kept().size()));
        members.put("art", new JsonString("/tv/radio.svg"));
        return new JsonObject(members);
    }

    /**
     * The folder of the stations kept and the ready-made lists; past
     * {@link #FAVORITES}, the stations kept, in the order they were; past {@link #FIND},
     * those the directory finds for the words; past {@link #POPULAR},
     * {@link #GENRE} or {@link #LANGUAGE}, the stations of that list. A root
     * that is not of music has none.
     *
     * @param rest what follows the radio folder's name in the path: nothing, or "/" and one of those
     */
    private Optional<JsonObject> listRadio(Location root, String rest) {
        if (!root.root() || library.rootOf(root.relative()).map(MediaRoot::type).orElse(null) != MediaRootType.MUSIC) {
            return Optional.empty();
        }
        String radioPath = Library.child(root.relative(), RADIO);
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("rootType", new JsonString("music"));
        body.put("loading", new JsonBoolean(false));
        body.put("radio", new JsonBoolean(true));
        body.put("radioHome", new JsonString(radioPath));
        if (rest.isEmpty()) {
            body.put("path", new JsonString(radioPath));
            body.put("name", new JsonString("Radio"));
            body.put("parent", new JsonString(root.relative()));
            List<JsonValue> entries = new ArrayList<>();
            int kept = stations.kept().size();
            entries.add(shelfRow(radioPath, FAVORITES, "Favorites", kept == 0
                    ? "The stations you keep: Down in Now playing, or a station's menu"
                    : kept + (kept == 1 ? " station" : " stations") + " you kept"));
            entries.add(shelfRow(radioPath, POPULAR, "Popular", "The stations listened to most"));
            for (RadioShelves.Shelf shelf : radioShelves()) {
                boolean genre = shelf.kind().equals(RadioShelves.GENRE);
                entries.add(shelfRow(radioPath, (genre ? GENRE : LANGUAGE) + shelf.value(), shelf.title(),
                        (genre ? "Stations playing " + shelf.value() : "Stations in " + RadioShelves.named(shelf.value()))
                                + " \u00b7 " + shelf.albums() + " of your albums"));
            }
            body.put("entries", new JsonArray(entries));
            return Optional.of(new JsonObject(body));
        }
        String list = rest.substring(1);
        if (list.equals(FAVORITES)) {
            body.put("name", new JsonString("Favorites"));
            body.put("path", new JsonString(radioPath + "/" + FAVORITES));
            body.put("parent", new JsonString(radioPath));
            body.put("entries", new JsonArray(stations.kept().stream().<JsonValue>map(this::stationRow).toList()));
            return Optional.of(new JsonObject(body));
        }
        Optional<List<RadioStation>> found;
        // Found words that start with "like" are music to be like.
        if (list.startsWith(FIND) && list.substring(FIND.length()).strip().toLowerCase(Locale.ROOT).startsWith("like ")) {
            list = LIKE + list.substring(FIND.length()).strip().substring("like ".length());
        }
        if (list.startsWith(LIKE) && !RadioLikeness.names(list.substring(LIKE.length())).isEmpty()) {
            List<String> names = RadioLikeness.names(list.substring(LIKE.length()));
            body.put("name", new JsonString("Stations like " + String.join(", ", names)));
            Optional<RadioLikeness.Likeness> likeness = radioLikeness.of(list.substring(LIKE.length()));
            if (likeness.isEmpty()) {
                body.put("path", new JsonString(radioPath + "/" + list.strip()));
                body.put("parent", new JsonString(radioPath));
                body.put("entries", new JsonArray(List.of()));
                body.put("error", new JsonString(radioLikeness.asks()
                        ? "Could not tell what music " + String.join(", ", names) + " is; try a genre instead"
                        : String.join(", ", names) + (names.size() == 1 ? " is" : " are")
                                + " not among your labelled music, and no text model is set up to ask about "
                                + (names.size() == 1 ? "it" : "them")));
                return Optional.of(new JsonObject(body));
            }
            body.put("overview", new JsonString("Stations playing " + String.join(", ", likeness.get().genres())));
            found = radioDirectory.genres(likeness.get().genres());
        } else if (list.startsWith(FIND) && !list.substring(FIND.length()).isBlank()) {
            String words = list.substring(FIND.length()).strip();
            body.put("name", new JsonString("Stations for \u201c" + words + "\u201d"));
            body.put("finding", new JsonString(words));
            found = radioDirectory.search(words);
        } else if (list.equals(POPULAR)) {
            body.put("name", new JsonString("Popular radio"));
            found = radioDirectory.popular();
        } else if (list.startsWith(GENRE) && !list.substring(GENRE.length()).isBlank()) {
            String genre = list.substring(GENRE.length()).strip();
            body.put("name", new JsonString(RadioShelves.named(genre) + " radio"));
            found = radioDirectory.genre(genre);
        } else if (list.startsWith(LANGUAGE) && !list.substring(LANGUAGE.length()).isBlank()) {
            String language = list.substring(LANGUAGE.length()).strip();
            body.put("name", new JsonString("Radio in " + RadioShelves.named(language)));
            found = radioDirectory.language(language);
        } else {
            return Optional.empty();
        }
        body.put("path", new JsonString(radioPath + "/" + list.strip()));
        body.put("parent", new JsonString(radioPath));
        found.ifPresent(stations::found);
        if (found.isEmpty()) {
            body.put("error", new JsonString("The station directory is not answering; try again in a while"));
        }
        body.put("entries", new JsonArray(found.orElse(List.of()).stream().<JsonValue>map(this::stationRow).toList()));
        return Optional.of(new JsonObject(body));
    }

    /** The ready-made lists for the music in the library, from what its albums were labelled with. */
    private List<RadioShelves.Shelf> radioShelves() {
        return RadioShelves.of(smartSoundtrack.map(SmartSoundtrack::labelsKnown)
                .orElseGet(() -> SmartSoundtrack.labelsIn(stateDirectory)));
    }

    /** A row opening a ready-made list of stations. */
    private static JsonObject shelfRow(String radioPath, String name, String title, String line) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("type", new JsonString("stations"));
        members.put("name", new JsonString(name));
        members.put("title", new JsonString(title));
        members.put("path", new JsonString(radioPath + "/" + name));
        members.put("line", new JsonString(line));
        return new JsonObject(members);
    }

    private JsonObject stationRow(RadioStation station) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("type", new JsonString("station"));
        members.put("name", new JsonString(station.id()));
        members.put("id", new JsonString(station.id()));
        members.put("title", new JsonString(station.name()));
        members.put("kept", new JsonBoolean(stations.isKept(station.id())));
        members.put("country", new JsonString(station.country()));
        members.put("tags", new JsonString(station.tags()));
        members.put("codec", new JsonString(station.codec()));
        members.put("bitrate", new JsonNumber(station.bitrate()));
        members.put("homepage", new JsonString(station.homepage()));
        // The station's own picture, from its own site; the page shows a symbol where it does not come.
        if (station.favicon().startsWith("http://") || station.favicon().startsWith("https://")) {
            members.put("art", new JsonString(station.favicon()));
        }
        return new JsonObject(members);
    }

    /**
     * The radio stations: {@code GET ?playing=<id>} says what the station says
     * is playing; {@code POST {"keep": id}} keeps one found, {@code {"drop": id}}
     * lets one go.
     */
    private void handleRadio(HttpExchange exchange) throws IOException {
        if (!radioOn) {
            respondJson(exchange, 404, error("Radio is turned off in the settings"));
            return;
        }
        if (isRead(exchange)) {
            String id = query(exchange).getOrDefault("playing", "");
            Map<String, JsonValue> body = new LinkedHashMap<>();
            radioRelay.playing(id).ifPresent(title -> body.put("title", new JsonString(title)));
            respondJson(exchange, 200, new JsonObject(body));
            return;
        }
        if (!exchange.getRequestMethod().equals("POST")) {
            respondJson(exchange, 405, error("Use GET or POST"));
            return;
        }
        JsonObject request;
        try {
            request = Json.parseObject(new String(exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES),
                    StandardCharsets.UTF_8));
        } catch (JsonException e) {
            respondJson(exchange, 400, error("Send {\"keep\": id} or {\"drop\": id}"));
            return;
        }
        Optional<String> keep = request.nonBlankString("keep");
        Optional<String> drop = request.nonBlankString("drop");
        if (keep.isPresent()) {
            if (!stations.keep(keep.get())) {
                respondJson(exchange, 404, error("That station was not found lately; find it again"));
                return;
            }
            respondJson(exchange, 200, new JsonObject(Map.of("kept", new JsonBoolean(true))));
        } else if (drop.isPresent()) {
            stations.drop(drop.get());
            respondJson(exchange, 200, new JsonObject(Map.of("kept", new JsonBoolean(false))));
        } else {
            respondJson(exchange, 400, error("Send {\"keep\": id} or {\"drop\": id}"));
        }
    }

    /**
     * A station's sound, {@code ?id=}, passed on as it comes, for as long as
     * the page listens; only stations kept or found lately.
     */
    private void handleRadioStream(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Optional<RadioStation> station = radioOn ? stations.station(query(exchange).getOrDefault("id", ""))
                : Optional.empty();
        if (station.isEmpty()) {
            respondJson(exchange, 404, error("There is no such station"));
            return;
        }
        RadioRelay.Answer answer;
        try {
            answer = radioRelay.open(station.get().url());
        } catch (IOException e) {
            LOG.info(() -> "The station " + station.get().name() + " could not be played: " + e.getMessage());
            respondJson(exchange, 502, error("The station is not answering"));
            return;
        }
        try (answer) {
            String type = answer.header("content-type").map(value -> value.split(";")[0].strip())
                    .filter(value -> value.startsWith("audio/") || value.startsWith("application/ogg"))
                    .map(value -> value.equals("audio/aacp") || value.equals("audio/x-aac") ? "audio/aac" : value)
                    .orElse(station.get().codec().startsWith("AAC") ? "audio/aac" : "audio/mpeg");
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream page = exchange.getResponseBody()) {
                radioRelay.relay(station.get().id(), answer, page);
            } catch (IOException e) {
                // The page stopped listening, or the station stopped sending: either ends it.
            }
        }
    }

    /** The topics a folder offers to pick by mood: photographs' at a photo root's top, the slideshows' music. */
    private List<Map.Entry<String, String>> topicsOf(Location location) {
        MediaRootType type = library.rootOf(location.relative()).map(MediaRoot::type).orElse(MediaRootType.GENERAL);
        if (type == MediaRootType.PHOTOS && location.relative().indexOf('/') < 0) {
            return topics.photos().stream().map(topic -> Map.entry(topic.title(), topic.request())).toList();
        }
        if (type == MediaRootType.MUSIC
                && soundtrackFolder.filter(location.path().toAbsolutePath().normalize()::equals).isPresent()) {
            return topics.music().stream().map(topic -> Map.entry(topic.title(), topic.request())).toList();
        }
        return List.of();
    }

    /** The folder of ready-made topics inside a folder that offers them; empty where it offers none. */
    private Optional<JsonObject> listMoods(Location within) {
        List<Map.Entry<String, String>> offered = topicsOf(within);
        if (offered.isEmpty()) {
            return Optional.empty();
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("path", new JsonString(Library.child(within.relative(), MOODS)));
        body.put("name", new JsonString("Moods"));
        body.put("parent", new JsonString(within.relative()));
        library.rootOf(within.relative()).ifPresent(root ->
                body.put("rootType", new JsonString(root.type().name().toLowerCase(Locale.ROOT))));
        body.put("loading", new JsonBoolean(false));
        body.put("topics", topicItems(offered));
        body.put("entries", new JsonArray(List.of()));
        return Optional.of(new JsonObject(body));
    }

    /** The row that opens the folder of ready-made topics, first among a folder's own. */
    private static JsonObject moodsRow(Location within, int count, MediaRootType type) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("type", new JsonString("moods"));
        members.put("name", new JsonString(MOODS));
        members.put("title", new JsonString("Moods"));
        members.put("path", new JsonString(Library.child(within.relative(), MOODS)));
        members.put("kind", new JsonString(type.name().toLowerCase(Locale.ROOT)));
        members.put("count", new JsonNumber(count));
        // Its own picture: a sun in sunglasses for photographs, a grinning record in headphones for music.
        members.put("art", new JsonString(type == MediaRootType.MUSIC ? "/tv/moods-music.svg" : "/tv/moods-photos.svg"));
        return new JsonObject(members);
    }

    private JsonObject listRoots() {
        List<JsonValue> entries = new ArrayList<>();
        dailyPick.map(DailyPick::today).filter(today -> !today.picks().isEmpty() || today.pending())
                .ifPresent(today -> entries.add(picksRow(today)));
        for (MediaRoot root : library.roots()) {
            entries.add(folderEntry(root.displayName(), root.displayName(), root.displayName()));
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("path", new JsonString(""));
        body.put("name", new JsonString(""));
        body.put("parent", JsonNull.INSTANCE);
        body.put("loading", new JsonBoolean(false));
        body.put("entries", new JsonArray(entries));
        return new JsonObject(body);
    }

    private JsonObject listFolder(Location location) {
        Optional<Listing> listing = listings.list(location.path());
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("path", new JsonString(location.relative()));
        body.put("name", new JsonString(location.name()));
        body.put("parent", location.parent().<JsonValue>map(JsonString::new).orElse(JsonNull.INSTANCE));
        // The kind of root decides, for one, whether the next episode plays by itself.
        library.rootOf(location.relative()).ifPresent(root ->
                body.put("rootType", new JsonString(root.type().name().toLowerCase(Locale.ROOT))));
        MediaRootType folderRootType = library.rootOf(location.relative()).map(MediaRoot::type)
                .orElse(MediaRootType.GENERAL);
        // Where its folders can offer radio like them.
        if (radioOn && folderRootType == MediaRootType.MUSIC) {
            body.put("radioHome", new JsonString(Library.child(location.relative().split("/")[0], RADIO)));
        }
        // The folder as it is known, "The Gods Must Be Crazy (1980)", not its release's name.
        Optional<ScrapedMetadata> known = location.root() ? Optional.empty()
                : scraping.folder(folderRootType, location.path());
        known.ifPresent(scraped -> {
            body.put("title", new JsonString(scraped.displayTitle()));
            scraped.year().ifPresent(year -> body.put("year", new JsonNumber(year)));
        });
        body.put("trail", trail(location.relative(), folderRootType));
        // Not an error: the share is slow, the read carries on, ask again.
        body.put("loading", new JsonBoolean(listing.isEmpty()));
        List<JsonValue> entries = new ArrayList<>();
        if (listing.isPresent()) {
            listing.get().error().ifPresent(message -> body.put("error", new JsonString(message)));
            MediaRootType rootType = folderRootType;
            // A film in parts is one film, listed at its first part.
            Map<String, FilmParts.Film> inParts = filmsInParts(listing.get(), rootType);
            // A film alone in its folder is the film the folder is known as.
            long videos = listing.get().entries().stream().filter(entry -> !entry.directory())
                    .filter(entry -> !inParts.containsKey(entry.name())
                            || inParts.get(entry.name()).first().equals(entry.name()))
                    .count();
            Optional<ScrapedMetadata> lone = rootType == MediaRootType.MOVIES && videos == 1 ? known : Optional.empty();
            List<String> parents = parentsOf(location.relative());
            for (Entry entry : listing.get().entries()) {
                String childPath = Library.child(location.relative(), entry.name());
                FilmParts.Film film = entry.directory() ? null : inParts.get(entry.name());
                if (film != null && !film.first().equals(entry.name())) {
                    continue;
                }
                if (film != null) {
                    entries.add(filmInPartsRow(location, entry, film, listing.get(), parents, lone));
                } else if (entry.directory()) {
                    Path child = location.path().resolve(entry.name());
                    scraping.offer(rootType, child);
                    // A folder keeps its whole name: "Shrek 2 (2004)" inside "Shrek"
                    // is a film of its own, not "2 (2004)".
                    JsonObject row = folderEntry(entry.name(), childPath, DisplayNames.forDirectory(child));
                    entries.add(withScraped(row, scraping.folder(rootType, child)));
                } else {
                    entries.add(videoRow(location, entry, listing.get(), rootType, parents, lone));
                }
            }
            if (rootType == MediaRootType.TV) {
                continuing(location, body);
            }
        }
        // In a photo root a folder's pictures are what it holds, after its folders.
        if (listing.isPresent() && library.rootOf(location.relative()).map(MediaRoot::type)
                .filter(MediaRootType.PHOTOS::equals).isPresent()) {
            body.put("slideshowSeconds", new JsonNumber(photos.slideshowSeconds()));
            body.put("soundtrack", new JsonBoolean(soundtrack.configured()));
            body.put("labelled", new JsonNumber(photos.labelledCount()));
            withoutFfmpeg(PhotoResizer.NATIVE ? "Photographs cannot be shown" : "Some photographs (a telephone's HEIC) cannot be shown")
                    .ifPresent(text -> body.put("ffmpegMissing", new JsonString(text)));
            for (Entry photo : listing.get().photos()) {
                entries.add(photoEntry(photo, Library.child(location.relative(), photo.name())));
            }
        }
        // In a music root a folder's tracks follow its folders, with the folder's cover.
        if (listing.isPresent() && library.rootOf(location.relative()).map(MediaRoot::type)
                .filter(MediaRootType.MUSIC::equals).isPresent()) {
            withoutFfmpeg("Mixes cannot be made").ifPresent(text -> body.put("ffmpegMissing", new JsonString(text)));
            for (Entry track : listing.get().tracks()) {
                entries.add(trackEntry(track, Library.child(location.relative(), track.name()), location.relative()));
            }
        }
        // Films in a folder of their own, a trilogy's, play and are listed as they came out;
        // a root's own list stays by name.
        boolean films = library.rootOf(location.relative()).map(MediaRoot::type).filter(MediaRootType.MOVIES::equals)
                .isPresent();
        if (films && !foldersBelowRoot(location.relative()).isEmpty()) {
            entries = inReleaseOrder(entries);
        }
        // A run of episodes: one finished leads to the next, whatever the root.
        body.put("episodes", new JsonBoolean(listing.isPresent() && EpisodeOrder.isRun(listing.get().entries().stream()
                .filter(entry -> !entry.directory()).map(Entry::name).toList())));
        // A music root starts with its radio stations, a folder of their own.
        if (radioOn && location.root()
                && library.rootOf(location.relative()).map(MediaRoot::type).orElse(null) == MediaRootType.MUSIC) {
            entries.addFirst(radioRow(location));
        }
        // The ready-made topics are a folder of their own, first, apart from the folders on disk.
        List<Map.Entry<String, String>> offered = listing.isPresent() ? topicsOf(location) : List.of();
        if (!offered.isEmpty()) {
            entries.addFirst(moodsRow(location, offered.size(),
                    library.rootOf(location.relative()).map(MediaRoot::type).orElse(MediaRootType.GENERAL)));
        }
        body.put("entries", new JsonArray(entries));
        return new JsonObject(body);
    }

    /** The films in parts among a folder's videos, by the name of each of their parts; only in a root of films. */
    private static Map<String, FilmParts.Film> filmsInParts(Listing listing, MediaRootType rootType) {
        if (rootType != MediaRootType.MOVIES) {
            return Map.of();
        }
        Map<String, FilmParts.Film> byPart = new HashMap<>();
        for (FilmParts.Film film : FilmParts.among(listing.entries().stream().filter(entry -> !entry.directory())
                .map(Entry::name).toList())) {
            film.parts().forEach(part -> byPart.put(part, film));
        }
        return byPart;
    }

    /**
     * A film in parts' one row: its first part's, named without the part,
     * running as long as its parts together, watched once its last part is.
     * Where it may be converted, it is offered for converting, which makes
     * one file of it; {@code partPaths} and {@code partMedia} list the parts, for a page to play
     * one after another where it is not converted.
     */
    private JsonObject filmInPartsRow(Location folder, Entry first, FilmParts.Film film, Listing listing,
            List<String> parents, Optional<ScrapedMetadata> instead) {
        JsonObject row = videoRow(folder, first, listing, MediaRootType.MOVIES, parents, instead);
        Map<String, JsonValue> members = new LinkedHashMap<>(row.members());
        String plainTitle = presentable(DisplayNames.forFileName(first.name()), parents);
        if (row.string("title").filter(plainTitle::equals).isPresent()) {
            String folderName = folder.path().getFileName() == null ? folder.name()
                    : folder.path().getFileName().toString();
            members.put("title", new JsonString(presentable(DisplayNames.forFileName(
                    film.joinedName(folderName, VideoFiles.extensionOf(first.name()))), parents)));
        }
        Map<String, Entry> byName = new HashMap<>();
        listing.entries().forEach(entry -> byName.put(entry.name(), entry));
        long size = 0;
        double seconds = 0;
        boolean lengthKnown = true;
        Boolean ready = Boolean.TRUE;
        String reason = null;
        List<JsonValue> media = new ArrayList<>();
        List<JsonValue> paths = new ArrayList<>();
        for (String part : film.parts()) {
            Entry entry = byName.get(part);
            Path file = folder.path().resolve(part);
            Optional<Fact> fact = entry == null ? Optional.empty()
                    : facts.lookup(file, entry.size(), entry.lastModified());
            size += entry == null ? 0 : entry.size();
            Optional<Duration> length = fact.flatMap(Fact::duration);
            lengthKnown &= length.isPresent();
            seconds += length.map(duration -> duration.toMillis() / 1000.0).orElse(0.0);
            if (fact.isEmpty()) {
                ready = ready == Boolean.FALSE ? Boolean.FALSE : null;
            } else if (!fact.get().ready()) {
                ready = Boolean.FALSE;
                reason = reason == null ? fact.get().reason() : reason;
            }
            paths.add(new JsonString(Library.child(folder.relative(), part)));
            media.add(new JsonString("/media?path=" + encode(Library.child(folder.relative(), part))));
        }
        members.put("parts", new JsonNumber(film.parts().size()));
        members.put("size", new JsonNumber(size));
        members.put("duration", lengthKnown ? new JsonNumber(seconds) : JsonNull.INSTANCE);
        members.put("watched", new JsonBoolean(viewing.isWatched(folder.path().resolve(film.parts().getLast()))));
        boolean convertible = conversions.allows(library.withinRoot(Library.child(folder.relative(), first.name())),
                first.name());
        if (convertible && ready != null) {
            // Played as one only once it is one file.
            members.put("tvReady", new JsonBoolean(false));
            members.put("reason", new JsonString(reason != null ? reason : "in " + film.parts().size() + " parts"));
            members.put("convertible", new JsonBoolean(true));
            members.put("replaces", new JsonBoolean(conversions.replaces(
                    library.withinRoot(Library.child(folder.relative(), first.name())))));
        } else {
            members.put("tvReady", ready == null ? JsonNull.INSTANCE : new JsonBoolean(ready));
            if (reason != null) {
                members.put("reason", new JsonString(reason));
            } else {
                members.remove("reason");
            }
            members.put("convertible", new JsonBoolean(false));
            members.remove("replaces");
        }
        members.put("partPaths", new JsonArray(paths));
        members.put("partMedia", new JsonArray(media));
        return new JsonObject(members);
    }

    /**
     * The folders above, within the root: their names echoed at the front of
     * a row say nothing the page does not already show.
     */
    private static List<String> parentsOf(String relative) {
        List<String> segments = List.of(relative.split("/"));
        return segments.subList(Math.min(1, segments.size()), segments.size());
    }

    /** A video's row, with what scraping learned of it, and of an episode where it stands. */
    private JsonObject videoRow(Location folder, Entry entry, Listing listing, MediaRootType rootType,
            List<String> parents) {
        return videoRow(folder, entry, listing, rootType, parents, Optional.empty());
    }

    /**
     * A video's row, as above; {@code instead} is what is known of it where
     * scraping learned nothing of the file itself: a film alone in its folder
     * is the film the folder is known as.
     */
    private JsonObject videoRow(Location folder, Entry entry, Listing listing, MediaRootType rootType,
            List<String> parents, Optional<ScrapedMetadata> instead) {
        Path video = folder.path().resolve(entry.name());
        Optional<ScrapedMetadata> own = scraping.video(rootType, video);
        JsonObject row = withScraped(videoEntry(entry, Library.child(folder.relative(), entry.name()), folder,
                listing, parents), own.isPresent() ? own : instead);
        return rootType == MediaRootType.TV
                ? withEpisode(row, entry.name(), scraping.episode(rootType, video), parents)
                : row;
    }

    /** How deep in a series its episodes are looked for, as deep as the page plays a folder. */
    private static final int SERIES_DEPTH = 6;

    /** How many series, the last seen first, the top of a root of series offers to continue. */
    private static final int MOST_CONTINUED = 10;

    /** One video of a series, with the folder it is in. */
    private record Episode(Location folder, Listing listing, Entry entry) {
        Path path() {
            return folder.path().resolve(entry.name());
        }
    }

    /**
     * Adds the way to go on watching: at the top of a root of series, a row
     * for each series seen lately, the last seen first; in a series, or in a
     * season of one, the series' own. The top never waits for a folder still
     * being read: it says it is not complete, for the page to ask again.
     */
    private void continuing(Location location, Map<String, JsonValue> body) {
        ViewingState.Seen seen = viewing.seen();
        if (location.root()) {
            Optional<MediaRoot> root = library.rootOf(location.relative());
            if (root.isEmpty()) {
                return;
            }
            Continuing found = seriesToContinue(location, root.get(), seen);
            body.put("continues", new JsonArray(found.rows().stream().<JsonValue>map(Continued::row).toList()));
            if (!found.complete()) {
                body.put("continuesPending", new JsonBoolean(true));
            }
            return;
        }
        Optional<MediaRoot> root = library.rootOf(location.relative());
        if (root.isEmpty()) {
            return;
        }
        // In a series, or a season of one, the series' own row; none in a folder that only gathers series.
        seriesOf(location.path(), root.get().path(), true).series()
                .filter(series -> isSeriesOfSeen(series, root.get().path(), seen))
                .filter(series -> !setAside.hides(series, lastSeenIn(series, seen)))
                .flatMap(series -> folderAt(location, root.get(), series))
                .flatMap(series -> episodesOf(series, true).flatMap(found -> continueRow(series, found, seen)))
                .ifPresent(row -> body.put("continue", row));
    }

    /** The series a folder of videos is part of, if found; not complete while a folder it needs is being read. */
    private record SeriesFolder(Optional<Path> series, boolean complete) {
    }

    /**
     * The series a folder of videos is part of: the folder itself, or, where
     * it is a season among the seasons of its folder, that folder. A folder
     * named like a season among folders that are not ("Nu.pogodi.S01-16" in a
     * folder of cartoons) is a series of its own. None for the root itself.
     *
     * @param wait whether to wait for folders still being read, or start
     *             reading them and answer not complete
     */
    private SeriesFolder seriesOf(Path folder, Path root, boolean wait) {
        Path series = folder;
        while (!series.equals(root) && series.getParent() != null && !series.getParent().equals(root)
                && Seasons.isSeason(series.getFileName().toString())) {
            Path parent = series.getParent();
            Optional<Listing> listing = wait ? listings.list(parent) : listings.known(parent);
            if (listing.isEmpty()) {
                return new SeriesFolder(Optional.empty(), false);
            }
            List<String> folders = listing.get().entries().stream().filter(Entry::directory).map(Entry::name).toList();
            long seasons = folders.stream().filter(Seasons::isSeason).count();
            if (seasons * 2 <= folders.size()) {
                break;
            }
            series = parent;
        }
        return new SeriesFolder(series.equals(root) || !series.startsWith(root) ? Optional.empty() : Optional.of(series),
                true);
    }

    /** When anything in this folder was last played; the beginning of time where nothing was. */
    private static Instant lastSeenIn(Path folder, ViewingState.Seen seen) {
        return seen.played().entrySet().stream().filter(played -> played.getKey().startsWith(folder))
                .map(Map.Entry::getValue).max(Comparator.naturalOrder()).orElse(Instant.MIN);
    }

    /** Whether a video seen or marked watched is an episode of this series, and not of one inside it. */
    private boolean isSeriesOfSeen(Path series, Path root, ViewingState.Seen seen) {
        return Stream.concat(seen.played().keySet().stream(), seen.watched().stream())
                .filter(path -> path.startsWith(series) && !path.equals(series))
                .map(Path::getParent).distinct()
                .anyMatch(folder -> seriesOf(folder, root, true).series().filter(series::equals).isPresent());
    }

    /** A folder of the root, found by where it is on disk, as a {@link Location}. */
    private Optional<Location> folderAt(Location within, MediaRoot root, Path folder) {
        String relative = within.relative().split("/")[0];
        for (Path name : root.path().relativize(folder)) {
            relative = Library.child(relative, name.toString());
        }
        return library.resolve(relative);
    }

    /**
     * Takes a row out of Continue watching: {@code {"path": …}}, a series'
     * folder or a film, as the row's {@code series}, or else its
     * {@code next}, names it. It comes back once something of it is played.
     */
    private void setAside(HttpExchange exchange) throws IOException {
        JsonObject request;
        try {
            byte[] bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES);
            request = Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (JsonException e) {
            respondJson(exchange, 400, error("Send {\"path\": the series or the film}"));
            return;
        }
        Optional<Location> location = request.string("path").flatMap(library::resolve);
        if (location.isEmpty() || location.get().root() || !Files.exists(location.get().path())) {
            respondJson(exchange, 404, error("There is no such series or film"));
            return;
        }
        setAside.add(location.get().path(), Instant.now());
        respondJson(exchange, 200, new JsonObject(Map.of()));
    }

    /** A row to go on watching, and when what it goes on with was last seen. */
    private record Continued(JsonObject row, Instant seen) {
    }

    /** Rows to go on watching, and whether every folder they needed had been read. */
    private record Continuing(List<Continued> rows, boolean complete) {
    }

    /**
     * The series of a root of series seen lately, the last seen first, each
     * at the episode that comes next. Never waits for a folder: one not read
     * yet starts being read, and the answer says it is not complete.
     */
    private Continuing seriesToContinue(Location location, MediaRoot root, ViewingState.Seen seen) {
        Map<Path, Instant> series = new LinkedHashMap<>();
        boolean complete = true;
        for (Map.Entry<Path, Instant> played : seen.played().entrySet()) {
            Path path = played.getKey();
            if (series.size() >= MOST_CONTINUED) {
                break;
            }
            if (path.startsWith(root.path()) && root.path().relativize(path).getNameCount() >= 2) {
                SeriesFolder found = seriesOf(path.getParent(), root.path(), false);
                complete &= found.complete();
                found.series().ifPresent(folder -> series.putIfAbsent(folder, played.getValue()));
            }
        }
        List<Continued> rows = new ArrayList<>();
        for (Map.Entry<Path, Instant> each : series.entrySet()) {
            if (setAside.hides(each.getKey(), each.getValue())) {
                continue;
            }
            Optional<Location> folder = folderAt(location, root, each.getKey());
            if (folder.isEmpty()) {
                continue;
            }
            Optional<List<Episode>> episodes = episodesOf(folder.get(), false);
            complete &= episodes.isPresent();
            episodes.flatMap(found -> continueRow(folder.get(), found, seen))
                    .ifPresent(row -> rows.add(new Continued(row, each.getValue())));
        }
        return new Continuing(rows, complete);
    }

    /** Past this part of an episode, going on with the series means the next one; the page agrees. */
    private static final double NEARLY_OVER_FRACTION = 2.0 / 3;

    private static boolean nearlyOver(ResumePoint point) {
        return point.durationSeconds() > 0 && point.positionSeconds() > point.durationSeconds() * NEARLY_OVER_FRACTION;
    }

    /** A start shorter than this was a look, not a viewing: the page asks to resume only past it too. */
    private static final double WORTH_RESUMING_SECONDS = 30;

    /**
     * The films of a root that is not of series, stopped part of the way and
     * not watched, the last seen first, in the shape of a series' row: a
     * title, and the film as {@code next}, with no {@code series} to go on
     * through.
     */
    private Continuing filmsToContinue(MediaRoot root, ViewingState.Seen seen) {
        List<Continued> rows = new ArrayList<>();
        boolean complete = true;
        for (Map.Entry<Path, Instant> played : seen.played().entrySet()) {
            Path path = played.getKey();
            if (rows.size() >= MOST_CONTINUED) {
                break;
            }
            if (!path.startsWith(root.path()) || path.equals(root.path()) || seen.watched().contains(path)
                    || setAside.hides(path, played.getValue())
                    || viewing.resume(path).filter(point -> point.positionSeconds() >= WORTH_RESUMING_SECONDS)
                            .isEmpty()) {
                continue;
            }
            Path parent = path.getParent();
            Optional<Location> folder = (parent.equals(root.path()) ? Optional.of(root.displayName())
                    : clientPath(parent, root.type())).flatMap(library::resolve);
            if (folder.isEmpty()) {
                continue;
            }
            Optional<Listing> listing = listings.known(folder.get().path());
            if (listing.isEmpty()) {
                complete = false;
                continue;
            }
            Optional<Entry> entry = listing.get().entry(path.getFileName().toString());
            if (entry.isEmpty()) {
                continue;
            }
            long videos = listing.get().entries().stream().filter(each -> !each.directory()).count();
            Optional<ScrapedMetadata> lone = root.type() == MediaRootType.MOVIES && videos == 1 && !folder.get().root()
                    ? scraping.folder(MediaRootType.MOVIES, folder.get().path()) : Optional.empty();
            JsonObject film = videoRow(folder.get(), entry.get(), listing.get(), root.type(),
                    parentsOf(folder.get().relative()), lone);
            String title = film.nonBlankString("title").orElse(entry.get().name())
                    + film.longValue("year").map(year -> " (" + year + ")").orElse("");
            Map<String, JsonValue> members = new LinkedHashMap<>();
            members.put("title", new JsonString(title));
            members.put("next", film);
            rows.add(new Continued(new JsonObject(members), played.getValue()));
        }
        return new Continuing(rows, complete);
    }

    /** The folder, at the top of the library, of today's pick: a name no folder on disk can have. */
    static final String PICKS = ":picks";

    /** The row, at the top of the library, that opens today's pick. */
    private static JsonObject picksRow(DailyPick.Today today) {
        long films = today.picks().stream().filter(pick -> pick.kind() == DailyPick.Kind.FILM).count();
        long series = today.picks().size() - films;
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("type", new JsonString("picks"));
        members.put("name", new JsonString(PICKS));
        members.put("title", new JsonString("Today's pick"));
        members.put("path", new JsonString(PICKS));
        members.put("line", new JsonString(today.picks().isEmpty() ? "Being chosen…"
                : count(films, "film") + " and " + count(series, "series") + " you don't have, chosen for your taste"));
        return new JsonObject(members);
    }

    private static String count(long number, String word) {
        return number + " " + (number == 1 || word.endsWith("s") ? word : word + "s");
    }

    /** Today's pick as a folder: the films, then the series, each a row to read about and turn down. */
    private JsonObject listPicks(DailyPick.Today today) {
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("path", new JsonString(PICKS));
        body.put("name", new JsonString("Today's pick"));
        body.put("parent", new JsonString(""));
        body.put("loading", new JsonBoolean(false));
        body.put("picks", new JsonBoolean(true));
        body.put("entries", new JsonArray(pickRows(today)));
        if (today.pending()) {
            body.put("pending", new JsonBoolean(true));
        }
        if (today.picks().isEmpty() && !today.pending()) {
            body.put("error", new JsonString("Nothing to pick today: TMDB recommended nothing the library lacks"));
        }
        return new JsonObject(body);
    }

    private List<JsonValue> pickRows(DailyPick.Today today) {

        return today.picks().stream().<JsonValue>map(pick -> {
            Map<String, JsonValue> members = new LinkedHashMap<>(DailyPick.toJson(pick).members());
            members.put("type", new JsonString("pick"));
            members.put("name", new JsonString(pick.kind().word + ":" + pick.title().id()));
            pick.title().posterUrl().ifPresent(poster -> members.put("art", new JsonString(poster)));
            DailyPick.searchLink(pick.kind() == DailyPick.Kind.FILM ? settings.scraping().pickFilmSearchUrl()
                            : settings.scraping().pickSeriesSearchUrl(), pick.title())
                    .ifPresent(link -> members.put("search", new JsonString(link)));
            return new JsonObject(members);
        }).toList();
    }

    /**
     * Today's pick: {@code GET} the films and series chosen, and whether a
     * newer choice is still being made; {@code POST {"kind": "film", "id":
     * …}} turns one down for good.
     */
    private void handlePicks(HttpExchange exchange) throws IOException {
        if (dailyPick.isEmpty()) {
            respondJson(exchange, 404, error("Today's pick needs a TMDB key in Settings"));
            return;
        }
        if (exchange.getRequestMethod().equals("POST")) {
            JsonObject request;
            try {
                byte[] bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES);
                request = Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
            } catch (JsonException e) {
                respondJson(exchange, 400, error("Send {\"kind\": \"film\" or \"series\", \"id\": …}"));
                return;
            }
            Optional<DailyPick.Kind> kind = request.string("kind").flatMap(DailyPick::kindOf);
            Optional<Long> id = request.longValue("id");
            if (kind.isEmpty() || id.isEmpty() || !dailyPick.get().turnDown(kind.get(), id.get())) {
                respondJson(exchange, 404, error("That is not among today's pick"));
                return;
            }
            respondJson(exchange, 200, listPicks(dailyPick.get().today()));
            return;
        }
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET, or POST to turn one down"));
            return;
        }
        DailyPick.Today today = dailyPick.get().today();
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("entries", new JsonArray(pickRows(today)));
        if (today.pending()) {
            body.put("pending", new JsonBoolean(true));
        }
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * The library's films and series as TMDB knows them, from what title
     * scraping kept in the state folder, each weighed by how much of it was
     * watched: the media's shares are not read.
     */
    private List<DailyPick.Owned> ownedTitles() {
        Path scraped = stateDirectory.resolve(TitleScraping.FOLDER_NAME);
        ViewingState.Seen seen = viewing.seen();
        List<DailyPick.Owned> owned = new ArrayList<>();
        try (DirectoryStream<Path> folders = Files.newDirectoryStream(scraped, Files::isDirectory)) {
            for (Path folder : folders) {
                ownedTitle(folder, ScrapedMetadataStore.MOVIE_FILE_NAME, DailyPick.Kind.FILM, seen)
                        .or(() -> ownedTitle(folder, ScrapedMetadataStore.SERIES_FILE_NAME, DailyPick.Kind.SERIES, seen))
                        .ifPresent(owned::add);
            }
        } catch (IOException e) {
            LOG.log(Level.INFO, e, () -> "The titles identified could not be read from " + scraped);
        }
        return owned;
    }

    private static Optional<DailyPick.Owned> ownedTitle(Path folder, String fileName, DailyPick.Kind kind,
            ViewingState.Seen seen) {
        try {
            Path file = folder.resolve(fileName);
            if (!Files.isRegularFile(file)) {
                return Optional.empty();
            }
            Optional<ScrapedMetadata> metadata = ScrapedMetadataStore.fromJson(
                    Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)));
            if (metadata.isEmpty() || !metadata.get().provider().equalsIgnoreCase("TMDB")) {
                return Optional.empty();
            }
            Path subjectFile = folder.resolve("subject.txt");
            Optional<Path> subject = Files.isRegularFile(subjectFile)
                    ? Optional.of(Path.of(Files.readString(subjectFile, StandardCharsets.UTF_8).strip()))
                    : Optional.empty();
            int weight = subject.map(path -> seen.watched().stream().anyMatch(each -> each.startsWith(path)) ? 3
                    : seen.played().keySet().stream().anyMatch(each -> each.startsWith(path)) ? 2 : 1).orElse(1);
            ScrapedMetadata known = metadata.get();
            return Optional.of(new DailyPick.Owned(kind, known.providerId(),
                    known.title() + known.year().map(year -> " (" + year + ")").orElse(""), weight));
        } catch (IOException | JsonException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** How many rows Continue watching offers: few enough that the library is still a short way down. */
    static final int CONTINUE_WATCHING = 8;

    /**
     * Continue watching, at the top of the library: the series to go on with
     * from every root of series, and the films stopped part of the way from
     * the other roots of videos, the last seen first.
     */
    private void handleContinue(HttpExchange exchange) throws IOException {
        if (exchange.getRequestMethod().equals("POST")) {
            setAside(exchange);
            return;
        }
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET, or POST to take a row out"));
            return;
        }
        ViewingState.Seen seen = viewing.seen();
        List<Continued> all = new ArrayList<>();
        boolean complete = true;
        for (MediaRoot root : library.roots()) {
            Optional<Location> location = library.resolve(root.displayName());
            if (location.isEmpty() || root.type() == MediaRootType.PHOTOS || root.type() == MediaRootType.MUSIC) {
                continue;
            }
            Continuing found = root.type() == MediaRootType.TV
                    ? seriesToContinue(location.get(), root, seen) : filmsToContinue(root, seen);
            all.addAll(found.rows());
            complete &= found.complete();
        }
        List<JsonValue> rows = all.stream().sorted(Comparator.comparing(Continued::seen).reversed())
                .limit(CONTINUE_WATCHING).<JsonValue>map(Continued::row).toList();
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("entries", new JsonArray(rows));
        // As at the top of a root of series: a folder not read yet, and the page asks again.
        if (!complete) {
            body.put("pending", new JsonBoolean(true));
        }
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * A series' videos in the order the page plays them: the folders in a
     * folder, a season after the one before it, then its own videos.
     *
     * @param wait whether to wait for folders still being read, or start
     *             reading them and answer empty
     */
    private Optional<List<Episode>> episodesOf(Location series, boolean wait) {
        List<Episode> episodes = new ArrayList<>();
        return gather(series, 0, wait, episodes) ? Optional.of(episodes) : Optional.empty();
    }

    private boolean gather(Location folder, int depth, boolean wait, List<Episode> episodes) {
        Optional<Listing> listing = wait ? listings.list(folder.path()) : listings.known(folder.path());
        if (listing.isEmpty()) {
            return false;
        }
        boolean complete = true;
        for (Entry entry : listing.get().entries()) {
            if (!entry.directory()) {
                episodes.add(new Episode(folder, listing.get(), entry));
            } else if (depth < SERIES_DEPTH) {
                // Every folder is asked for, so that those not read yet are all read at once.
                complete &= gather(new Location(Library.child(folder.relative(), entry.name()),
                        folder.path().resolve(entry.name()), false), depth + 1, wait, episodes);
            }
        }
        return complete;
    }

    /** The row that goes on with a series, at the episode that comes next; none when nothing does. */
    private Optional<JsonObject> continueRow(Location series, List<Episode> episodes, ViewingState.Seen seen) {
        return SeriesProgress.next(episodes.stream().map(Episode::path).toList(), seen.played(), seen.watched(),
                        path -> viewing.resume(path).filter(TvServer::nearlyOver).isPresent())
                .map(index -> {
                    Episode next = episodes.get(index);
                    JsonObject folder = withScraped(folderEntry(series.name(), series.relative(),
                            DisplayNames.forDirectory(series.path())), scraping.folder(MediaRootType.TV, series.path()));
                    Map<String, JsonValue> members = new LinkedHashMap<>();
                    members.put("series", new JsonString(series.relative()));
                    members.put("title", folder.get("title").orElse(new JsonString(series.name())));
                    members.put("next", videoRow(next.folder(), next.entry(), next.listing(), MediaRootType.TV,
                            parentsOf(next.folder().relative())));
                    return new JsonObject(members);
                });
    }

    /** The topics to pick by mood, by their titles and what they stand for. */
    private static JsonArray topicItems(List<Map.Entry<String, String>> topics) {
        return new JsonArray(topics.stream().<JsonValue>map(topic -> new JsonObject(Map.of(
                "title", new JsonString(topic.getKey()), "request", new JsonString(topic.getValue())))).toList());
    }

    /**
     * The slideshows' music, labelled, for the topics to be chosen from; empty
     * while its tracks are still being found, or where it is not labelled.
     */
    private Optional<MoodTopics.Music> labelledMusic() {
        if (smartSoundtrack.isEmpty() || soundtrackFolder.isEmpty()) {
            return Optional.empty();
        }
        Soundtrack.Tracks tracks = soundtrack.tracks();
        if (!tracks.complete()) {
            return Optional.empty();
        }
        Path folder = soundtrackFolder.get();
        Map<String, List<String>> given = clientPath(folder, MediaRootType.MUSIC)
                .map(base -> givenToAlbums(base, tracks.tracks())).orElse(Map.of());
        return Optional.of(new MoodTopics.Music(tracks.tracks(),
                album -> smartSoundtrack.flatMap(smart -> smart.labelOf(folder, album)),
                album -> given.getOrDefault(album, List.of())));
    }

    /**
     * The folders above this one, from its root down, each with the name the
     * page shows for it: the title scraping knows it by, else its own name.
     */
    private JsonArray trail(String relative, MediaRootType rootType) {
        List<JsonValue> steps = new ArrayList<>();
        String[] segments = relative.isEmpty() ? new String[0] : relative.split("/");
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < segments.length - 1; i++) {
            if (i > 0) {
                path.append('/');
            }
            path.append(segments[i]);
            String name = segments[i];
            String shown = i == 0 ? name : library.resolve(path.toString())
                    .flatMap(step -> scraping.folder(rootType, step.path()))
                    .map(ScrapedMetadata::displayTitle).orElse(name);
            steps.add(new JsonObject(Map.of("path", new JsonString(path.toString()), "title", new JsonString(shown))));
        }
        return new JsonArray(steps);
    }

    /**
     * The rows with the folders, and apart from them the videos, in the order
     * of their years, where every one of them has a year and there are two or
     * more; those of one year keep their order, and the rest stay as they were.
     */
    static List<JsonValue> inReleaseOrder(List<JsonValue> rows) {
        List<JsonValue> ordered = new ArrayList<>(rows);
        for (String type : List.of("dir", "video")) {
            List<Integer> places = new ArrayList<>();
            for (int i = 0; i < ordered.size(); i++) {
                if (ordered.get(i) instanceof JsonObject row && row.nonBlankString("type").filter(type::equals).isPresent()) {
                    places.add(i);
                }
            }
            List<JsonValue> kind = places.stream().map(ordered::get).toList();
            if (kind.size() < 2 || !kind.stream().allMatch(row -> yearOf(row).isPresent())) {
                continue;
            }
            List<JsonValue> sorted = kind.stream().sorted(Comparator.comparingDouble(row -> yearOf(row).orElseThrow()))
                    .toList();
            for (int i = 0; i < places.size(); i++) {
                ordered.set(places.get(i), sorted.get(i));
            }
        }
        return ordered;
    }

    private static Optional<Double> yearOf(JsonValue row) {
        return row instanceof JsonObject object
                ? object.get("year").flatMap(year -> year instanceof JsonNumber(double value) && value > 0
                        ? Optional.of(value) : Optional.empty())
                : Optional.empty();
    }

    /** A row with what scraping learned about it: the title as the database knows it, and the year. */
    private static JsonObject withScraped(JsonObject row, Optional<ScrapedMetadata> scraped) {
        if (scraped.isEmpty()) {
            return row;
        }
        Map<String, JsonValue> members = new LinkedHashMap<>(row.members());
        members.put("title", new JsonString(scraped.get().displayTitle()));
        scraped.get().year().ifPresent(year -> members.put("year", new JsonNumber(year)));
        scraped.get().overview().ifPresent(overview -> members.put("overview", new JsonString(overview)));
        return new JsonObject(members);
    }

    /**
     * A name as the media center's list shows it: less the folders' echo at its
     * front, and less an episode tag that leaves at the front, so "Breaking Bad
     * S01E01 Pilot" inside "Breaking Bad" reads "Pilot".
     */
    private static String presentable(String displayName, List<String> parents) {
        return DisplayNames.withoutLeadingEpisodeTag(ParentPrefixes.withoutParentPrefix(displayName, parents));
    }

    /**
     * An episode's row: with its name, "The One with the Sonogram at the End",
     * and its story, where the guide knows it, both names for a double
     * episode; otherwise the name the file gives it, less the series' name
     * and the release's noise, or "Episode 24" where it gives none. Where it
     * stands goes beside it, for the page to say in words: never a code.
     */
    static JsonObject withEpisode(JsonObject row, String fileName, TitleScraping.EpisodeLookup episode,
            List<String> parents) {
        Map<String, JsonValue> members = new LinkedHashMap<>(row.members());
        episode.position().ifPresent(position -> {
            members.put("season", new JsonNumber(position.season()));
            members.put("episode", new JsonNumber(position.episode()));
        });
        if (!episode.found().isEmpty()) {
            List<String> names = episode.found().stream().map(EpisodeDetails::name).distinct().toList();
            members.put("title", new JsonString(String.join(" & ", names)));
            EpisodeDetails first = episode.found().getFirst();
            members.put("season", new JsonNumber(first.season()));
            members.put("episode", new JsonNumber(first.episode()));
            first.overview().ifPresent(overview -> members.put("overview", new JsonString(overview)));
            return new JsonObject(members);
        }
        List<String> echoes = new ArrayList<>(parents);
        echoes.addAll(episode.seriesTitles());
        String tidied = presentable(DisplayNames.forFileName(fileName), echoes);
        Optional<String> own = EpisodeReading.meaningful(tidied);
        if (own.isPresent()) {
            members.put("title", new JsonString(own.get()));
        } else if (episode.position().isPresent()) {
            members.put("title", new JsonString("Episode " + episode.position().get().episode()));
        }
        return new JsonObject(members);
    }

    /** The size of a photograph's picture in the list and beside it. */
    private static final int PHOTO_PREVIEW = 640;

    private static JsonObject photoEntry(Entry photo, String childPath) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("type", new JsonString("photo"));
        members.put("name", new JsonString(photo.name()));
        int dot = photo.name().lastIndexOf('.');
        members.put("title", new JsonString(dot > 0 ? photo.name().substring(0, dot) : photo.name()));
        members.put("path", new JsonString(childPath));
        members.put("modified", new JsonNumber(photo.lastModified()));
        members.put("art", new JsonString("/photo?path=" + encode(childPath)
                + "&w=" + PHOTO_PREVIEW + "&h=" + PHOTO_PREVIEW));
        return new JsonObject(members);
    }

    /** The folders a track is in, nearest first, past the root's own name. */
    private static List<String> folderNames(String folderPath) {
        List<String> names = new ArrayList<>(List.of(folderPath.split("/")));
        if (!names.isEmpty()) {
            names.removeFirst();
        }
        Collections.reverse(names);
        return names;
    }

    private static JsonObject trackEntry(Entry track, String childPath, String folderPath) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("type", new JsonString("track"));
        members.put("name", new JsonString(track.name()));
        members.put("title", new JsonString(MusicFiles.title(track.name(), folderNames(folderPath))));
        members.put("path", new JsonString(childPath));
        members.put("size", new JsonNumber(track.size()));
        members.put("art", new JsonString("/art?path=" + encode(folderPath)));
        return new JsonObject(members);
    }

    private static JsonObject folderEntry(String name, String childPath, String title) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("type", new JsonString("dir"));
        members.put("name", new JsonString(name));
        members.put("title", new JsonString(title));
        members.put("path", new JsonString(childPath));
        members.put("art", new JsonString("/art?path=" + encode(childPath)));
        return new JsonObject(members);
    }

    private JsonObject videoEntry(Entry entry, String childPath, Location folder, Listing listing,
            List<String> parents) {
        Path file = folder.path().resolve(entry.name());
        Optional<Fact> fact = facts.lookup(file, entry.size(), entry.lastModified());
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("type", new JsonString("video"));
        members.put("name", new JsonString(entry.name()));
        members.put("title", new JsonString(presentable(DisplayNames.forFileName(entry.name()), parents)));
        members.put("path", new JsonString(childPath));
        members.put("size", new JsonNumber(entry.size()));
        // null while the file is still being looked at; the page shows that
        // as "checking" and asks again.
        members.put("tvReady", fact.<JsonValue>map(known -> new JsonBoolean(known.ready())).orElse(JsonNull.INSTANCE));
        fact.filter(known -> !known.ready())
                .ifPresent(known -> members.put("reason", new JsonString(known.reason())));
        members.put("duration", fact.flatMap(Fact::duration)
                .<JsonValue>map(duration -> new JsonNumber(duration.toMillis() / 1000.0))
                .orElse(JsonNull.INSTANCE));
        boolean convertible = fact.map(known -> !known.ready()).orElse(false)
                && conversions.allows(library.withinRoot(childPath), entry.name());
        members.put("convertible", new JsonBoolean(convertible));
        if (convertible) {
            members.put("replaces", new JsonBoolean(conversions.replaces(library.withinRoot(childPath))));
        }
        conversions.status(file).ifPresent(status -> members.put("conversion", conversionJson(status, folder)));
        members.put("watched", new JsonBoolean(viewing.isWatched(file)));
        members.put("resume", viewing.resume(file).<JsonValue>map(TvServer::resumeJson).orElse(JsonNull.INSTANCE));
        members.put("art", new JsonString("/art?path=" + encode(childPath)));
        members.put("media", new JsonString("/media?path=" + encode(childPath)));
        List<String> beside = allSubtitles(entry.name(), listing.fileNames());
        List<String> sources = beside.stream()
                .map(name -> "/media?path=" + encode(Library.child(folder.relative(), name))).toList();
        if (!sources.isEmpty()) {
            members.put("subtitles", new JsonString(sources.getFirst()));
        }
        members.put("subtitleTracks", subtitleTracks(sources,
                beside.stream().map(name -> subtitleLabel(entry.name(), name)).toList()));
        return new JsonObject(members);
    }

    private static JsonObject resumeJson(ResumePoint point) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("position", new JsonNumber(point.positionSeconds()));
        members.put("duration", new JsonNumber(point.durationSeconds()));
        return new JsonObject(members);
    }

    /**
     * The WebVTT file sitting next to a video: {@code Film.vtt} for
     * {@code Film.mp4}, or failing that one with a language before the
     * extension, {@code Film.en.vtt} — the name ingest gives subtitles that
     * arrived as {@code Film.en.srt}. Of several, the first by name.
     */
    static Optional<String> subtitles(String videoName, Set<String> fileNames) {
        return allSubtitles(videoName, fileNames).stream().findFirst();
    }

    /**
     * Every WebVTT file beside a video, in the order {@link #subtitles} takes
     * the first of: {@code Film.vtt}, then those with a language, by name.
     */
    static List<String> allSubtitles(String videoName, Set<String> fileNames) {
        String base = VideoFiles.withoutExtension(videoName).toLowerCase(Locale.ROOT);
        List<String> found = new ArrayList<>();
        fileNames.stream()
                .filter(name -> name.toLowerCase(Locale.ROOT).equals(base + ".vtt"))
                .sorted()
                .forEach(found::add);
        fileNames.stream()
                .filter(name -> languageOf(base, name).isPresent())
                .sorted()
                .forEach(found::add);
        return found;
    }

    /** "English" for {@code Film.en.vtt}, "Subtitles" for {@code Film.vtt}. */
    static String subtitleLabel(String videoName, String fileName) {
        String base = VideoFiles.withoutExtension(videoName).toLowerCase(Locale.ROOT);
        return languageOf(base, fileName).map(tag -> {
            String language = tag.split("[-_]")[0];
            String named = Locale.forLanguageTag(language).getDisplayLanguage(Locale.ENGLISH);
            return named.isBlank() || named.equalsIgnoreCase(language) ? tag : named;
        }).orElse("Subtitles");
    }

    /**
     * The language between a video's name and {@code .vtt} — a language tag,
     * not the name of another video that merely starts the same
     * ("Film.Part2.vtt" is not one).
     */
    private static Optional<String> languageOf(String base, String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        // "Film.vtt" itself has nothing between the name and the extension.
        if (!lower.startsWith(base + ".") || !lower.endsWith(".vtt")
                || lower.length() <= base.length() + 1 + ".vtt".length()) {
            return Optional.empty();
        }
        String middle = lower.substring(base.length() + 1, lower.length() - ".vtt".length());
        return middle.matches("[a-z]{2,3}(?:[-_][a-z0-9]{2,8})?") ? Optional.of(middle) : Optional.empty();
    }

    /** The subtitle tracks a page can offer: where each is, and what to call it. */
    private static JsonArray subtitleTracks(List<String> sources, List<String> labels) {
        List<JsonValue> tracks = new ArrayList<>();
        for (int i = 0; i < sources.size(); i++) {
            Map<String, JsonValue> track = new LinkedHashMap<>();
            track.put("src", new JsonString(sources.get(i)));
            track.put("label", new JsonString(labels.get(i)));
            tracks.add(new JsonObject(track));
        }
        return new JsonArray(tracks);
    }

    // -- progress ------------------------------------------------------------------

    private void handleProgress(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equals("POST")) {
            respondJson(exchange, 405, error("Use POST"));
            return;
        }
        JsonObject request;
        try {
            byte[] bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES);
            request = Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (JsonException e) {
            respondJson(exchange, 400, error("Send {\"path\": …, \"position\": …, \"duration\": …}"));
            return;
        }
        Optional<Location> location = request.string("path").flatMap(library::resolve);
        Optional<Double> position = number(request, "position");
        Optional<Double> duration = number(request, "duration");
        if (location.isEmpty() || location.get().root() || !VideoFiles.isVideoFileName(location.get().name())) {
            respondJson(exchange, 404, error("There is no such video"));
            return;
        }
        if (position.isEmpty() || duration.isEmpty() || position.get() < 0 || duration.get() < 0) {
            respondJson(exchange, 400, error("position and duration are seconds, and not negative"));
            return;
        }
        // A video converted while it was being watched reports under its old
        // name until the page is told the new one.
        Path video = conversions.replacement(location.get().path()).orElse(location.get().path());
        boolean watched = viewing.report(
                video,
                DisplayNames.forFileName(location.get().name()),
                ResumePoint.ofSeconds(position.get(), duration.get()));
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("ok", new JsonBoolean(true));
        body.put("watched", new JsonBoolean(watched));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * Marks a video, or everything inside a folder, watched or not watched; or
     * forgets where a video stopped. {@code {path, watched: true|false}} or
     * {@code {path, forgetResume: true}}. A folder marked not watched starts
     * over: where its videos stopped, and which was seen last, are forgotten.
     */
    /**
     * The labels given by hand to a photograph, a track or a folder of
     * either: GET tells its own and those from the folders above, POST
     * {"path": …, "labels": "a, b" or ["a", "b"]} gives it these in place of
     * its own.
     */
    private void handleLabels(HttpExchange exchange) throws IOException {
        boolean post = exchange.getRequestMethod().equals("POST");
        JsonObject request = new JsonObject(Map.of());
        if (post) {
            try {
                byte[] bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES);
                request = Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
            } catch (JsonException e) {
                respondJson(exchange, 400, error("Send {\"path\": …, \"labels\": \"a, b\"}"));
                return;
            }
        }
        String asked = post ? request.string("path").orElse("") : query(exchange).getOrDefault("path", "");
        Optional<Location> location = library.resolve(asked);
        Optional<MediaRootType> type = location.flatMap(found -> library.rootOf(found.relative())).map(MediaRoot::type);
        if (location.isEmpty() || location.get().root() || !Files.exists(location.get().path())
                || type.isEmpty() || type.get() != MediaRootType.PHOTOS && type.get() != MediaRootType.MUSIC) {
            respondJson(exchange, 404, error("There is no such photograph, track or folder"));
            return;
        }
        String path = location.get().relative();
        if (post) {
            List<String> words = switch (request.members().get("labels")) {
                case JsonString text -> ManualLabels.parse(text.value());
                case JsonArray list -> list.elements().stream().filter(JsonString.class::isInstance)
                        .map(word -> ((JsonString) word).value()).toList();
                case null, default -> List.of();
            };
            List<String> kept = manualLabels.set(path, words);
            LOG.info(() -> "Labels for " + path + ": " + (kept.isEmpty() ? "none" : String.join(", ", kept)));
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("path", new JsonString(path));
        body.put("own", strings(manualLabels.own(path)));
        body.put("inherited", strings(manualLabels.inherited(path)));
        respondJson(exchange, 200, new JsonObject(body));
    }

    private static JsonArray strings(List<String> words) {
        return new JsonArray(words.stream().<JsonValue>map(JsonString::new).toList());
    }

    /** The folders a photograph is in, from its root's on, and the labels given it by hand: told to the model. */
    private Photos.Known knownOutside(Path photo) {
        Optional<String> path = clientPath(photo);
        if (path.isEmpty()) {
            return new Photos.Known(List.of(), List.of());
        }
        // The root's own folder on disk, rather than the name it is shown by, with the folders below it:
        // any may name the place ("malta"), or nothing ("foto1").
        List<String> folders = new ArrayList<>();
        for (MediaRoot root : library.roots()) {
            if (root.type() == MediaRootType.PHOTOS && photo.startsWith(root.path())) {
                Optional.ofNullable(root.path().getFileName()).ifPresent(name -> folders.add(name.toString()));
                Path parent = root.path().relativize(photo).getParent();
                if (parent != null) {
                    parent.forEach(name -> folders.add(name.toString()));
                }
                break;
            }
        }
        return new Photos.Known(folders, manualLabels.all(path.get()));
    }

    /** The labels, a photograph without a position of its own given its folder's place. */
    private Map<Path, PhotoNotes.Labelled> withFolderPlaces(Map<Path, PhotoNotes.Labelled> labels) {
        Map<Path, PhotoNotes.Labelled> placed = new HashMap<>(labels);
        labels.forEach((file, label) -> {
            if (label.place().isEmpty() && file.getParent() != null) {
                folderPlaces.place(file.getParent()).ifPresent(place -> placed.put(file, new PhotoNotes.Labelled(
                        label.description(), label.tags(), label.people(), Optional.of(place), label.taken())));
            }
        });
        return placed;
    }

    /** Where a photograph's folder was taken, for one that says nothing itself. */
    private Optional<String> folderPlace(Path photo) {
        return Optional.ofNullable(photo.getParent()).flatMap(folderPlaces::place);
    }

    /** A folder's names from the top of its photo library down, the library's own left out. */
    private Optional<List<String>> folderNames(Path folder) {
        return clientPath(folder).map(path -> {
            List<String> names = new ArrayList<>(List.of(path.split("/")));
            names.removeFirst();
            return names;
        });
    }

    /**
     * Every photograph the model labelled, with the labels given by hand to it
     * or its folders added to its own; and the photographs labelled only by
     * hand, so that a search finds them too.
     */
    private Map<Path, PhotoNotes.Labelled> photoLabels() {
        Map<Path, PhotoNotes.Labelled> labels = withFolderPlaces(photos.labels());
        if (manualLabels.isEmpty()) {
            return labels;
        }
        Map<Path, PhotoNotes.Labelled> joined = new HashMap<>();
        labels.forEach((file, label) -> {
            List<String> given = clientPath(file).map(manualLabels::all).orElse(List.of());
            if (given.isEmpty()) {
                joined.put(file, label);
            } else {
                List<String> tags = new ArrayList<>(label.tags());
                given.stream().filter(word -> !tags.contains(word)).forEach(tags::add);
                joined.put(file, new PhotoNotes.Labelled(label.description(), tags, label.people(), label.place(),
                        label.taken()));
            }
        });
        manualLabels.given().forEach((path, words) -> library.resolve(path)
                .filter(found -> library.rootOf(found.relative()).map(MediaRoot::type)
                        .filter(MediaRootType.PHOTOS::equals).isPresent())
                .map(Location::path)
                .filter(file -> !joined.containsKey(file) && Files.isRegularFile(file))
                .ifPresent(file -> joined.put(file, new PhotoNotes.Labelled("", manualLabels.all(path), 0,
                        Optional.empty(), 0))));
        return joined;
    }

    /**
     * The labels given by hand to each album of a music folder's tracks: to
     * the album, the folders above it, or any of its tracks.
     *
     * @param base   the music folder's path as the page knows it
     * @param tracks its tracks, relative to it
     */
    private Map<String, List<String>> givenToAlbums(String base, List<String> tracks) {
        if (manualLabels.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> given = new HashMap<>();
        SmartSoundtrack.albums(tracks).forEach((album, inside) -> {
            String albumPath = album.isEmpty() ? base : base.isEmpty() ? album : base + "/" + album;
            Set<String> words = new LinkedHashSet<>(manualLabels.all(albumPath));
            for (String track : inside) {
                words.addAll(manualLabels.own(base.isEmpty() ? track : base + "/" + track));
            }
            if (!words.isEmpty()) {
                given.put(album, List.copyOf(words));
            }
        });
        return given;
    }

    private void handleWatched(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equals("POST")) {
            respondJson(exchange, 405, error("Use POST"));
            return;
        }
        JsonObject request;
        try {
            byte[] bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES);
            request = Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (JsonException e) {
            respondJson(exchange, 400, error("Send {\"path\": …, \"watched\": true or false}"));
            return;
        }
        Optional<Location> location = request.string("path").flatMap(library::resolve);
        // The whole of a media root is too much to mark by mistake.
        if (location.isEmpty() || location.get().root() || !Files.exists(location.get().path())) {
            respondJson(exchange, 404, error("There is no such file or folder"));
            return;
        }
        Path target = location.get().path();
        boolean folder = Files.isDirectory(target);
        if (!folder && !VideoFiles.isVideoFileName(location.get().name())) {
            respondJson(exchange, 404, error("There is no such video"));
            return;
        }
        Optional<Boolean> watched = request.get("watched").flatMap(value -> value instanceof JsonBoolean(boolean on)
                ? Optional.of(on)
                : Optional.empty());
        boolean forget = request.get("forgetResume").map(value -> value instanceof JsonBoolean(boolean on) && on)
                .orElse(false);
        int changed;
        if (forget && !folder) {
            changed = viewing.forgetResume(target) ? 1 : 0;
        } else if (watched.isPresent() && watched.get()) {
            changed = viewing.markWatched(folder ? videosIn(target) : List.of(target));
        } else if (watched.isPresent()) {
            changed = (folder ? viewing.startOver(target) : viewing.markUnwatched(target)) ? 1 : 0;
        } else {
            respondJson(exchange, 400, error("Say \"watched\": true or false, or \"forgetResume\": true for a video"));
            return;
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("ok", new JsonBoolean(true));
        body.put("changed", new JsonNumber(changed));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /** The videos inside a folder and its subfolders, as the page would list them: hidden folders left out. */
    private List<Path> videosIn(Path folder) throws IOException {
        List<Path> videos = new ArrayList<>();
        Files.walkFileTree(folder, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                if (!directory.equals(folder) && library.isHidden(directory.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && VideoFiles.isVideoFileName(file.getFileName().toString())) {
                    videos.add(file);
                }
                return videos.size() >= MAX_MARKED_AT_ONCE ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
        return videos;
    }

    // -- settings ------------------------------------------------------------------

    /**
     * {@code GET} answers every setting; {@code POST} with the same shape saves
     * a change and restarts the server with it.
     *
     * <p>Anyone on the network may change settings. A change is accepted only
     * from the server's own page, though: it has to carry a header no other
     * site's page can send without the server's leave, so a page open on some
     * other site cannot change settings behind the viewer's back.
     */
    private void handleSettings(HttpExchange exchange) throws IOException {
        if (isRead(exchange)) {
            Map<String, JsonValue> body = new LinkedHashMap<>();
            body.put("file", settingsPage.<JsonValue>map(page -> new JsonString(page.file().toString()))
                    .orElse(JsonNull.INSTANCE));
            body.put("editable", new JsonBoolean(settingsPage.isPresent()));
            body.put("settings", settingsPage.map(SettingsPage::shown).orElseGet(settings::toJson));
            respondJson(exchange, 200, new JsonObject(body));
            return;
        }
        if (!exchange.getRequestMethod().equals("POST")) {
            respondJson(exchange, 405, error("Use GET or POST"));
            return;
        }
        if (!fromOwnPage(exchange)) {
            respondJson(exchange, 403, error("Settings are changed from the server's own settings page"));
            return;
        }
        if (settingsPage.isEmpty()) {
            respondJson(exchange, 409, error("This server was not started from a configuration file it can change"));
            return;
        }
        JsonObject submitted;
        try {
            byte[] bytes = exchange.getRequestBody().readNBytes(MAX_SETTINGS_BYTES);
            submitted = Json.parseObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (JsonException e) {
            respondJson(exchange, 400, error("The settings could not be read: " + e.getMessage()));
            return;
        }
        TvSettings saved;
        try {
            saved = settingsPage.get().save(submitted);
        } catch (SettingsPage.Refused e) {
            respondJson(exchange, 400, error(e.getMessage()));
            return;
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        body.put("ok", new JsonBoolean(true));
        body.put("port", new JsonNumber(saved.server().port()));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * How long a track is, from its file, for a player that does not say:
     * {@code path} a track in the library, {@code track} one of the
     * slideshows' soundtrack. Empty when it cannot be told.
     */
    private void handleTrackLength(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Optional<Path> file = trackFile(query(exchange));
        if (file.isEmpty()) {
            respondJson(exchange, 404, error("There is no such track"));
            return;
        }
        Map<String, JsonValue> body = new LinkedHashMap<>();
        durationOf(file.get()).ifPresent(length -> body.put("seconds", new JsonNumber(length.toMillis() / 1000.0)));
        respondJson(exchange, 200, new JsonObject(body));
    }

    /**
     * A track as video, for the television: {@code path} one in the library,
     * {@code track} one of the slideshows' soundtrack. With {@code prepare}
     * it is only set to be made, for the page to ask for the next one ahead.
     */
    private void handleMusicVideo(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondText(exchange, 405, "Method not allowed");
            return;
        }
        Map<String, String> query = query(exchange);
        Optional<Path> track = trackFile(query);
        if (track.isEmpty()) {
            respondText(exchange, 404, "Not found");
            return;
        }
        if (query.containsKey("prepare")) {
            musicVideos.prepare(track.get());
            respondJson(exchange, 202, new JsonObject(Map.of()));
            return;
        }
        Optional<Path> video = musicVideos.video(track.get());
        if (video.isEmpty()) {
            respondText(exchange, 404, "This track cannot be made into video");
            return;
        }
        sendFile(exchange, video.get(), "max-age=3600");
    }

    /** A track named by {@code path} in the library or {@code track} in the soundtrack. */
    private Optional<Path> trackFile(Map<String, String> query) {
        return query.containsKey("track") ? soundtrack.file(query.get("track"))
                : library.resolve(query.getOrDefault("path", ""))
                        .filter(found -> MusicFiles.isAudioFileName(found.name()))
                        .map(Location::path)
                        .filter(Files::isRegularFile);
    }

    /** How many lines the television may write to the log in a minute. */
    private static final int TELEVISION_LINES_A_MINUTE = 120;
    private long televisionMinute;
    private int televisionLines;

    /**
     * A line from the page on the television, written to the log: what it
     * does with its music and the screen saver, where nothing else can see.
     */
    private void handleTelevisionLog(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equals("POST")) {
            respondJson(exchange, 405, error("Use POST"));
            return;
        }
        String line = new String(exchange.getRequestBody().readNBytes(500), StandardCharsets.UTF_8)
                .replaceAll("\\p{Cntrl}", " ").strip();
        boolean written = false;
        synchronized (this) {
            long minute = System.currentTimeMillis() / 60_000;
            if (minute != televisionMinute) {
                televisionMinute = minute;
                televisionLines = 0;
            }
            if (!line.isEmpty() && televisionLines < TELEVISION_LINES_A_MINUTE) {
                televisionLines++;
                written = true;
            }
        }
        if (written) {
            LOG.info(() -> "Television: " + line);
        }
        respondJson(exchange, 200, new JsonObject(Map.of()));
    }

    /** What the server is doing in the background, for the settings page's status tab. */
    /** {@code {"version": "…"}}: the pages' fingerprint, which a page left open compares with its own. */
    private void handlePagesVersion(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        respondJson(exchange, 200, new JsonObject(Map.of("version", new JsonString(Pages.version()))));
    }

    private void handleStatus(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        respondJson(exchange, 200, StatusReport.of(statusJobs(), conversions.all(),
                withoutFfmpeg("Some of the server's work cannot be done")));
    }

    /** The background jobs, each with why it is off where it is. */
    private List<StatusReport.Job> statusJobs() {
        String noModel = "It needs the Ollama key, on the Titles and keys tab";
        String noMusic = "No slideshow music folder is set, on the Photographs tab";
        String noChoosing = "Turn on \u201cChoose slideshow music to suit the photographs\u201d, on the Music tab";
        String labelling = !settings.photos().labelAll()
                ? "Turn on \u201cLabel every photograph\u201d, on the Photographs tab"
                : !settings.photos().describe()
                ? "It also needs \u201cDescribe each photograph\u201d, on the Photographs tab"
                : noModel;
        String music = settings.photos().soundtrackFolder().isEmpty() ? noMusic
                : !settings.music().smartSoundtrack() ? noChoosing : noModel;
        return List.of(
                new StatusReport.Job("photos", "Labelling photographs", labeller.map(PhotoLabeller::activity),
                        labelling),
                new StatusReport.Job("tempo", "Measuring the music's tempo",
                        soundtrack.configured() ? Optional.of(tempoPass.activity()) : Optional.empty(), noMusic),
                new StatusReport.Job("albums", "Labelling the music's albums",
                        smartSoundtrack.map(SmartSoundtrack::activity), music),
                new StatusReport.Job("tracks", "Labelling the music's tracks", trackMoods.map(TrackMoods::activity),
                        music),
                new StatusReport.Job("topics", "Making playlists and slideshows to pick by mood",
                        textModel(settings).map(model -> topics.activity()), noModel),
                new StatusReport.Job("places", "Finding where photographs without a position were taken",
                        Optional.of(folderPlaces.activity()), noModel));
    }

    /**
     * {@code GET} reports the language models' use and its cost; {@code POST}
     * from the settings page starts counting afresh.
     */
    private void handleUsage(HttpExchange exchange) throws IOException {
        if (isRead(exchange)) {
            respondJson(exchange, 200, UsageReport.of(scraping.usage(), settings.scraping()));
            return;
        }
        if (!exchange.getRequestMethod().equals("POST")) {
            respondJson(exchange, 405, error("Use GET or POST"));
            return;
        }
        if (!fromOwnPage(exchange)) {
            respondJson(exchange, 403, error("Counting is started afresh from the server's own settings page"));
            return;
        }
        scraping.usage().reset();
        respondJson(exchange, 200, UsageReport.of(scraping.usage(), settings.scraping()));
    }

    /**
     * {@code GET ?path=} lists the folders in a folder on this machine, for the
     * settings page's picker; an empty path lists the drives and known shares.
     * Only the settings page asks, so it carries that page's header.
     */
    private void handleBrowse(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        if (!fromOwnPage(exchange)) {
            respondJson(exchange, 403, error("Folders are browsed from the server's own settings page"));
            return;
        }
        String path = query(exchange).getOrDefault("path", "");
        FolderBrowser browser = FolderBrowser.forSettings(settings);
        // A share that has gone to sleep can keep a listing waiting for long:
        // the picker is told so rather than left hanging.
        Future<JsonObject> listing = executor.submit(() -> browser.browse(path));
        try {
            respondJson(exchange, 200, listing.get(BROWSE_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } catch (TimeoutException e) {
            listing.cancel(true);
            respondJson(exchange, 504, error("That folder is slow to answer; try again in a moment"));
        } catch (ExecutionException e) {
            String message = e.getCause() instanceof FolderBrowser.NotAFolder refused
                    ? refused.getMessage()
                    : "That folder cannot be read";
            respondJson(exchange, 404, error(message));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            respondJson(exchange, 503, error("The server is stopping"));
        }
    }

    /** The custom header a page from another site cannot send, and an origin that is this server's. */
    private static boolean fromOwnPage(HttpExchange exchange) {
        if (!"1".equals(exchange.getRequestHeaders().getFirst("X-Aurora-Settings"))) {
            return false;
        }
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        String host = exchange.getRequestHeaders().getFirst("Host");
        return origin == null || (host != null && (origin.equals("http://" + host) || origin.equals("https://" + host)));
    }

    // -- conversion ----------------------------------------------------------------

    /**
     * {@code GET ?path=} says how the conversion of a video is going;
     * {@code POST {"path": …}} starts it, or answers for the one under way.
     */
    private void handleConvert(HttpExchange exchange) throws IOException {
        String path;
        boolean start = exchange.getRequestMethod().equals("POST");
        if (start) {
            try {
                byte[] bytes = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES);
                path = Json.parseObject(new String(bytes, StandardCharsets.UTF_8)).string("path").orElse("");
            } catch (JsonException e) {
                respondJson(exchange, 400, error("Send {\"path\": …}"));
                return;
            }
        } else if (isRead(exchange)) {
            path = query(exchange).getOrDefault("path", "");
        } else {
            respondJson(exchange, 405, error("Use GET or POST"));
            return;
        }
        Optional<Location> location = library.resolve(path);
        if (location.isEmpty() || location.get().root() || !VideoFiles.isVideoFileName(location.get().name())) {
            respondJson(exchange, 404, error("There is no such video"));
            return;
        }
        Location video = location.get();
        Location folder = library.resolve(video.parent().orElse("")).orElse(video);
        if (!start) {
            Optional<Conversions.Status> status = conversions.status(video.path());
            if (status.isEmpty()) {
                respondJson(exchange, 404, error("This video is not being converted"));
                return;
            }
            respondJson(exchange, 200, conversionJson(status.get(), folder));
            return;
        }
        if (!conversions.allows(library.withinRoot(video.relative()), video.name())) {
            respondJson(exchange, 403, error("Converting is switched off for this video"));
            return;
        }
        if (!Files.isRegularFile(video.path())) {
            respondJson(exchange, 404, error("There is no such video"));
            return;
        }
        boolean replace = conversions.replaces(library.withinRoot(video.relative()));
        // A part of a film in parts converts the whole film, into one file.
        Optional<FilmParts.Film> film = library.rootOf(video.relative()).map(MediaRoot::type)
                .filter(MediaRootType.MOVIES::equals)
                .flatMap(ignored -> listings.list(folder.path()))
                .flatMap(listing -> FilmParts.of(video.name(), listing.entries().stream()
                        .filter(entry -> !entry.directory()).map(Entry::name).toList()));
        if (film.isPresent()) {
            List<Path> parts = film.get().parts().stream().map(part -> folder.path().resolve(part)).toList();
            respondJson(exchange, 200, conversionJson(conversions.request(parts, replace), folder));
            return;
        }
        respondJson(exchange, 200, conversionJson(conversions.request(video.path(), replace), folder));
    }

    private static JsonObject conversionJson(Conversions.Status status, Location folder) {
        Map<String, JsonValue> members = new LinkedHashMap<>();
        members.put("state", new JsonString(status.state().name().toLowerCase(Locale.ROOT)));
        members.put("progress", new JsonNumber(status.progress()));
        status.reason().ifPresent(reason -> members.put("reason", new JsonString(reason)));
        members.put("duration", status.duration()
                .<JsonValue>map(duration -> new JsonNumber(duration.toMillis() / 1000.0))
                .orElse(JsonNull.INSTANCE));
        String live = "/live/" + status.id() + "/";
        members.put("stream", status.streaming()
                ? new JsonString(live + ConversionPlan.LIVE_PLAYLIST)
                : JsonNull.INSTANCE);
        members.put("subtitles", status.streaming() && !status.subtitles().isEmpty()
                ? new JsonString(live + encode(status.subtitles().getFirst()))
                : JsonNull.INSTANCE);
        List<String> liveSources = status.streaming()
                ? status.subtitles().stream().map(name -> live + encode(name)).toList()
                : List.of();
        List<String> liveLabels = new ArrayList<>();
        for (int i = 0; i < liveSources.size(); i++) {
            liveLabels.add(liveSources.size() == 1 ? "Subtitles" : "Subtitles " + (i + 1));
        }
        members.put("subtitleTracks", subtitleTracks(liveSources, liveLabels));
        // A stream-only conversion's finished file is played from where it was made.
        status.watchFile().ifPresent(name -> members.put("media", new JsonString(live + name)));
        status.resultName().ifPresent(name -> {
            String resultPath = Library.child(folder.relative(), name);
            members.put("result", new JsonString(resultPath));
            members.put("media", new JsonString("/media?path=" + encode(resultPath)));
        });
        return new JsonObject(members);
    }

    /** The files of a live stream: {@code /live/<id>/<name>}. */
    private void handleLive(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondText(exchange, 405, "Method not allowed");
            return;
        }
        String[] parts = exchange.getRequestURI().getPath().substring("/live/".length()).split("/");
        Optional<Path> file = parts.length == 2 ? conversions.liveFile(parts[0], parts[1]) : Optional.empty();
        if (file.isEmpty()) {
            respondText(exchange, 404, "Not found");
            return;
        }
        // The playlist grows while the encode runs: never kept. A segment
        // never changes once written.
        boolean playlist = parts[1].endsWith(".m3u8");
        sendFile(exchange, file.get(), playlist ? "no-cache" : "max-age=3600");
    }

    // -- media ---------------------------------------------------------------------

    private void handleMedia(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondText(exchange, 405, "Method not allowed");
            return;
        }
        Optional<Location> location = library.resolve(query(exchange).getOrDefault("path", ""));
        if (location.isEmpty() || location.get().root() || !isServable(location.get().name())) {
            respondText(exchange, 404, "Not found");
            return;
        }
        OptionalDouble from = seconds(query(exchange).get("from"));
        if (from.isPresent() && VideoFiles.extensionOf(location.get().name()).equals("vtt")) {
            byte[] shifted = VttShift.from(new String(Files.readAllBytes(location.get().path()),
                    StandardCharsets.UTF_8), from.getAsDouble()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType(location.get().name()));
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, shifted.length);
            exchange.getResponseBody().write(shifted);
            return;
        }
        if (fromTelevision(exchange)) {
            // What the television's player asks for: always the whole file, as far as is known.
            String range = exchange.getRequestHeaders().getFirst("Range");
            LOG.info(() -> "Television asked for " + (range == null ? "all" : range) + " of "
                    + location.get().name() + (from.isPresent() ? " from " + from.getAsDouble() + " s" : ""));
            // Nothing of a video is kept by the television: a part kept from last time
            // must not stand in for the file. How the sending went is logged when it
            // ends: whether the share or the television was waited for tells what held a stuck video up.
            Sending sending = new Sending();
            try {
                sendFile(exchange, location.get().path(), "no-store", from, sending);
            } finally {
                LOG.info(() -> "Television was sent " + sending.summary() + " of " + location.get().name());
            }
            return;
        }
        sendFile(exchange, location.get().path(), "no-cache", from, new Sending());
    }

    /**
     * Where a video would begin if it were sent from a moment on: at a
     * keyframe, which may be seconds before. {@code after} is where a jump
     * forward sets out from, which it must get past. Null where the file
     * cannot be sent that way.
     */
    private void handleStart(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondJson(exchange, 405, error("Use GET"));
            return;
        }
        Map<String, String> query = query(exchange);
        Optional<Location> location = library.resolve(query.getOrDefault("path", ""));
        OptionalDouble at = seconds(query.get("at"));
        if (location.isEmpty() || location.get().root() || !VideoFiles.isVideoFileName(location.get().name())
                || at.isEmpty()) {
            respondJson(exchange, 404, error("There is no such video"));
            return;
        }
        Optional<Mp4Cut> cut = Optional.empty();
        if (TvReadiness.isCandidate(location.get().name())) {
            try (FileChannel channel = FileChannel.open(location.get().path(), StandardOpenOption.READ)) {
                cut = Mp4Cut.at(channel, at.getAsDouble(), seconds(query.get("after")));
            }
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        respondJson(exchange, 200, new JsonObject(Map.of("start", cut.<JsonValue>map(found ->
                new JsonNumber(Math.round(found.start() * 1000) / 1000.0)).orElse(JsonNull.INSTANCE))));
    }

    /** A moment in a video, from an address; empty when there is none, or it makes no sense. */
    private static OptionalDouble seconds(String value) {
        if (value == null) {
            return OptionalDouble.empty();
        }
        try {
            double seconds = Double.parseDouble(value);
            return Double.isFinite(seconds) && seconds >= 0 ? OptionalDouble.of(seconds) : OptionalDouble.empty();
        } catch (NumberFormatException e) {
            return OptionalDouble.empty();
        }
    }

    /**
     * Whether a television asks: by its browser's name, or from the address of
     * one, since its player may ask for the video under a name of its own.
     */
    private boolean fromTelevision(HttpExchange exchange) {
        InetAddress address = exchange.getRemoteAddress().getAddress();
        if (Pages.television(exchange.getRequestHeaders().getFirst("User-Agent"))) {
            televisions.add(address);
            return true;
        }
        return televisions.contains(address);
    }

    /** How one sending of a file went, and what it waited for. */
    static final class Sending {
        private final long started = System.nanoTime();
        private long length;
        private long sent;
        private long longestRead;
        private long longestWrite;

        void read(long nanos) {
            longestRead = Math.max(longestRead, nanos);
        }

        void wrote(int bytes, long nanos) {
            sent += bytes;
            wrote(nanos);
        }

        void wrote(long nanos) {
            longestWrite = Math.max(longestWrite, nanos);
        }

        String summary() {
            return String.format(Locale.ROOT, "%.1f of %.1f MB in %.1f s (longest wait: %.1f s for the share, %.1f s for the television)",
                    sent / 1e6, length / 1e6, seconds(System.nanoTime() - started), seconds(longestRead),
                    seconds(longestWrite));
        }

        private static double seconds(long nanos) {
            return nanos / 1e9;
        }
    }

    private static boolean isServable(String fileName) {
        return VideoFiles.isVideoFileName(fileName) || MusicFiles.isAudioFileName(fileName)
                || SUBTITLE_EXTENSIONS.contains(VideoFiles.extensionOf(fileName));
    }

    /**
     * Sends a file, or the part of it a Range header asks for, straight from
     * the disk to the socket through one small buffer.
     */
    private static void sendFile(HttpExchange exchange, Path file, String cacheControl) throws IOException {
        sendFile(exchange, file, cacheControl, OptionalDouble.empty(), new Sending());
    }

    /** @param from where an MP4 is to begin: sent as a file that starts there ({@link Mp4Cut}) */
    private static void sendFile(HttpExchange exchange, Path file, String cacheControl, OptionalDouble from,
            Sending sending) throws IOException {
        FileChannel channel;
        try {
            channel = FileChannel.open(file, StandardOpenOption.READ);
        } catch (IOException | RuntimeException e) {
            respondText(exchange, 404, "Not found");
            return;
        }
        try (channel) {
            Optional<Mp4Cut> cut = from.isPresent() ? Mp4Cut.at(channel, from.getAsDouble(), OptionalDouble.empty())
                    : Optional.empty();
            if (from.isPresent() && cut.isEmpty()) {
                respondText(exchange, 404, "This video cannot be sent from there");
                return;
            }
            byte[] head = cut.map(Mp4Cut::head).orElse(new byte[0]);
            long shift = cut.map(Mp4Cut::from).orElse(0L) - head.length;
            long size = cut.map(Mp4Cut::size).orElse(channel.size());
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            exchange.getResponseHeaders().set("Content-Type", contentType(file.getFileName().toString()));
            exchange.getResponseHeaders().set("Cache-Control", cacheControl);
            long start = 0;
            long length = size;
            int status = 200;
            switch (ByteRange.parse(exchange.getRequestHeaders().getFirst("Range"), size)) {
                case Request.Unsatisfiable() -> {
                    exchange.getResponseHeaders().set("Content-Range", "bytes */" + size);
                    exchange.sendResponseHeaders(416, -1);
                    return;
                }
                case Request.Part(ByteRange range) -> {
                    start = range.start();
                    length = range.length();
                    status = 206;
                    exchange.getResponseHeaders().set(
                            "Content-Range", "bytes " + range.start() + "-" + range.end() + "/" + size);
                }
                case Request.Whole() -> {
                }
            }
            if (exchange.getRequestMethod().equals("HEAD")) {
                exchange.getResponseHeaders().set("Content-Length", Long.toString(length));
                exchange.sendResponseHeaders(status, -1);
                return;
            }
            if (length == 0) {
                exchange.sendResponseHeaders(status, -1);
                return;
            }
            exchange.sendResponseHeaders(status, length);
            sending.length = length;
            try (OutputStream out = exchange.getResponseBody()) {
                if (start < head.length) {
                    int first = (int) Math.min(length, head.length - start);
                    out.write(head, (int) start, first);
                    sending.sent += first;
                    start += first;
                    length -= first;
                }
                copy(channel, start + shift, length, out, sending);
            }
        }
    }

    private static void copy(FileChannel channel, long start, long length, OutputStream out, Sending sending)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(COPY_BUFFER_BYTES, length));
        long position = start;
        long remaining = length;
        while (remaining > 0) {
            buffer.clear();
            buffer.limit((int) Math.min(buffer.capacity(), remaining));
            long before = System.nanoTime();
            int read = channel.read(buffer, position);
            sending.read(System.nanoTime() - before);
            if (read < 0) {
                // The file shrank under us; the client sees a short body.
                break;
            }
            before = System.nanoTime();
            try {
                out.write(buffer.array(), 0, read);
            } catch (IOException e) {
                sending.wrote(System.nanoTime() - before);
                throw e;
            }
            sending.wrote(read, System.nanoTime() - before);
            position += read;
            remaining -= read;
        }
    }

    // -- artwork -------------------------------------------------------------------

    private void handleArtwork(HttpExchange exchange) throws IOException {
        if (!isRead(exchange)) {
            respondText(exchange, 405, "Method not allowed");
            return;
        }
        Optional<Location> location = library.resolve(query(exchange).getOrDefault("path", ""));
        if (location.isEmpty()) {
            respondText(exchange, 404, "Not found");
            return;
        }
        Optional<Optional<Path>> artwork = artwork(location.get());
        if (artwork.isEmpty()) {
            // The folder is still being read; the page asks again.
            exchange.getResponseHeaders().set("Retry-After", "2");
            respondText(exchange, 503, "Still loading");
            return;
        }
        if (artwork.get().isEmpty() && isFolder(location.get())) {
            // A folder with no picture of its own borrows one: never an empty box.
            Borrowing borrowing = new Borrowing();
            Optional<String> photo = photoInside(location.get(), BORROW_DEPTH, borrowing);
            if (photo.isPresent()) {
                exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                exchange.getResponseHeaders().set("Location", "/photo?path=" + encode(photo.get())
                        + "&w=" + PHOTO_PREVIEW + "&h=" + PHOTO_PREVIEW);
                respondText(exchange, 302, "A photograph inside");
                return;
            }
            Optional<Path> borrowed = borrowedArtwork(location.get(), borrowing);
            if (borrowed.isPresent()) {
                // Kept short: the folder's own may yet be found, or a better one inside.
                sendFile(exchange, borrowed.get(), "max-age=300");
                return;
            }
            if (borrowing.waiting) {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                respondText(exchange, 404, "No artwork yet");
                return;
            }
        }
        if (artwork.get().isEmpty()) {
            // A cover being looked up is there the next time the folder is shown.
            boolean looking = covers.isPresent() && covers.get().looking(location.get().relative());
            exchange.getResponseHeaders().set("Cache-Control", looking ? "no-store" : "max-age=300");
            respondText(exchange, 404, "No artwork");
            return;
        }
        sendFile(exchange, artwork.get().get(), "max-age=3600");
    }

    /** How far down a folder looks for a picture to borrow: a root's genres' films. */
    private static final int BORROW_DEPTH = 2;
    /** How many of a folder's rows are looked at for one, at each level. */
    private static final int BORROW_WIDTH = 8;

    /** Whether a folder borrowing a picture met a folder still being read. */
    private static final class Borrowing {
        boolean waiting;
    }

    private boolean isFolder(Location location) {
        if (location.root()) {
            return true;
        }
        Optional<Listing> siblings = listings.list(location.path().getParent());
        return siblings.flatMap(listing -> listing.entry(location.name())).map(Entry::directory).orElse(false);
    }

    /**
     * The picture a folder without one of its own shows: a season its
     * series', any other the first found inside it, the films of a genre's
     * folder or a series' poster for its root, looking {@link #BORROW_DEPTH}
     * folders down. Only listings and posters already known are read; a
     * folder still being read is passed over, and noted.
     */
    private Optional<Path> borrowedArtwork(Location folder, Borrowing borrowing) {
        if (!folder.root() && Seasons.isSeason(folder.name())) {
            Optional<Path> series = folder.parent().flatMap(library::resolve).filter(parent -> !parent.root())
                    .flatMap(parent -> artwork(parent).orElse(Optional.empty()));
            if (series.isPresent()) {
                return series;
            }
        }
        return inside(folder, BORROW_DEPTH, borrowing);
    }

    private Optional<Path> inside(Location folder, int depth, Borrowing borrowing) {
        Optional<Listing> listing = listings.list(folder.path());
        if (listing.isEmpty()) {
            borrowing.waiting = true;
            return Optional.empty();
        }
        List<Entry> entries = listing.get().entries();
        List<Location> folders = new ArrayList<>();
        for (Entry entry : entries.subList(0, Math.min(BORROW_WIDTH, entries.size()))) {
            Optional<Location> child = library.resolve(Library.child(folder.relative(), entry.name()));
            if (child.isEmpty()) {
                continue;
            }
            Optional<Optional<Path>> own = artwork(child.get());
            if (own.isEmpty()) {
                borrowing.waiting = true;
            } else if (own.get().isPresent()) {
                return own.get();
            } else if (entry.directory()) {
                folders.add(child.get());
            }
        }
        if (depth > 1) {
            for (Location child : folders) {
                Optional<Path> found = inside(child, depth - 1, borrowing);
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.empty();
    }

    /** In a root of photographs, the first photograph in a folder or the folders in it. */
    private Optional<String> photoInside(Location folder, int depth, Borrowing borrowing) {
        if (library.rootOf(folder.relative()).map(MediaRoot::type).filter(MediaRootType.PHOTOS::equals).isEmpty()) {
            return Optional.empty();
        }
        Optional<Listing> listing = listings.list(folder.path());
        if (listing.isEmpty()) {
            borrowing.waiting = true;
            return Optional.empty();
        }
        if (!listing.get().photos().isEmpty()) {
            return Optional.of(Library.child(folder.relative(), listing.get().photos().getFirst().name()));
        }
        if (depth <= 1) {
            return Optional.empty();
        }
        List<Entry> entries = listing.get().entries();
        for (Entry entry : entries.subList(0, Math.min(BORROW_WIDTH, entries.size()))) {
            if (!entry.directory()) {
                continue;
            }
            Optional<String> found = library.resolve(Library.child(folder.relative(), entry.name()))
                    .flatMap(child -> photoInside(child, depth - 1, borrowing));
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    /**
     * The artwork for a folder or a video, chosen by the media center's own
     * rules from listings that are already in memory wherever they can be.
     *
     * @return empty while a listing it needs is still loading; an empty inner
     *         value when there is simply no artwork
     */
    private Optional<Optional<Path>> artwork(Location location) {
        boolean directory = location.root();
        Optional<Listing> siblings = Optional.empty();
        if (!directory) {
            Path parent = location.path().getParent();
            siblings = listings.list(parent);
            if (siblings.isEmpty()) {
                return Optional.empty();
            }
            Optional<Entry> entry = siblings.get().entry(location.name());
            if (entry.isEmpty()) {
                return Optional.of(Optional.empty());
            }
            directory = entry.get().directory();
        }
        if (directory) {
            Optional<Listing> own = listings.list(location.path());
            if (own.isEmpty()) {
                return Optional.empty();
            }
            // A cover in the folder wins; the poster scraping fetched comes next.
            boolean music = library.rootOf(location.relative()).map(MediaRoot::type)
                    .filter(MediaRootType.MUSIC::equals).isPresent();
            return Optional.of(ArtworkResolver.selectCover(own.get().fileNames()).map(location.path()::resolve)
                    .or(() -> scraping.poster(location.path()))
                    // An album's picture is often named after it: in music, any picture in the folder,
                    // else its cover looked up.
                    .or(() -> music ? MusicFiles.anyPicture(own.get().fileNames()).map(location.path()::resolve)
                            : Optional.empty())
                    .or(() -> music && !location.root() ? covers.flatMap(found -> found.cover(location.relative(),
                            () -> coverQuery(location, own.get()))) : Optional.empty()));
        }
        Set<String> names = siblings.get().fileNames();
        Path folder = location.path().getParent();
        return Optional.of(ArtworkResolver.selectSidecar(VideoFiles.withoutExtension(location.name()), names)
                .map(location.path()::resolveSibling)
                .or(() -> scraping.poster(location.path()))
                .or(() -> ArtworkResolver.selectCover(names).map(location.path()::resolveSibling))
                .or(() -> folder == null ? Optional.empty() : scraping.poster(folder))
                // An episode in a season's folder shows its series' poster.
                .or(() -> location.parent().flatMap(library::resolve)
                        .filter(season -> !season.root() && Seasons.isSeason(season.name()))
                        .flatMap(Location::parent).flatMap(library::resolve).filter(series -> !series.root())
                        .flatMap(series -> artwork(series).orElse(Optional.empty()))));
    }

    // -- plumbing ------------------------------------------------------------------

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }

    /**
     * A request from someone using the server: the background work holds
     * back from the shares while they do. The status page's own polling, the
     * model counts and the television's log lines are not that.
     */
    private HttpHandler asked(Handler handler) {
        return guarded(exchange -> {
            turns.asked();
            handler.handle(exchange);
        });
    }

    /** Closes the exchange whatever happens, and keeps one request's failure to itself. */
    private static HttpHandler guarded(Handler handler) {
        return exchange -> {
            try (exchange) {
                handler.handle(exchange);
            } catch (IOException e) {
                // Overwhelmingly a television that stopped listening: it seeks
                // by dropping the connection and asking for another range.
                LOG.log(Level.FINE, e, () -> "Request ended early: " + exchange.getRequestURI());
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, e, () -> "Request failed: " + exchange.getRequestURI());
                try {
                    respondText(exchange, 500, "Something went wrong");
                } catch (IOException | RuntimeException alreadyAnswering) {
                    LOG.log(Level.FINE, "Could not report the failure", alreadyAnswering);
                }
            }
        };
    }

    private static boolean isRead(HttpExchange exchange) {
        String method = exchange.getRequestMethod();
        return method.equals("GET") || method.equals("HEAD");
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> parameters = new LinkedHashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null) {
            return parameters;
        }
        for (String pair : raw.split("&")) {
            int equals = pair.indexOf('=');
            String key = equals < 0 ? pair : pair.substring(0, equals);
            String value = equals < 0 ? "" : pair.substring(equals + 1);
            try {
                parameters.put(URLDecoder.decode(key, StandardCharsets.UTF_8),
                        URLDecoder.decode(value, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                // A malformed escape: the parameter is dropped, not guessed at.
                LOG.log(Level.FINE, "Ignoring a malformed query parameter", e);
            }
        }
        return parameters;
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static Optional<Double> number(JsonObject document, String key) {
        return document.get(key).flatMap(value -> value instanceof JsonNumber(double number)
                ? Optional.of(number)
                : Optional.<Double>empty());
    }

    private static String contentType(String fileName) {
        return CONTENT_TYPES.getOrDefault(VideoFiles.extensionOf(fileName), "application/octet-stream");
    }

    private static JsonObject error(String message) {
        return new JsonObject(Map.of("error", new JsonString(message)));
    }

    private static void respondJson(HttpExchange exchange, int status, JsonObject body) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        respond(exchange, status, "application/json; charset=utf-8",
                Json.write(body).getBytes(StandardCharsets.UTF_8));
    }

    private static void respondText(HttpExchange exchange, int status, String text) throws IOException {
        respond(exchange, status, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    private static void respond(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        if (exchange.getRequestMethod().equals("HEAD")) {
            exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }
}

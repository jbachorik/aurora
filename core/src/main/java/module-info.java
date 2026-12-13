/**
 * The media center without a screen: media model, history, settings, JSON,
 * scraping, and converting video with ffmpeg for a television.
 *
 * <p>Nothing here knows about JavaFX, a player or a platform, so the module is
 * shared as it is by the JavaFX application and by the headless heads.
 */
module media.center.core {
    requires java.logging;
    // The scraper's client side: Ollama, TheTVDB, TMDB and poster downloads.
    requires java.net.http;

    exports mediacenter.config;
    exports mediacenter.convert;
    exports mediacenter.history;
    exports mediacenter.json;
    exports mediacenter.logging;
    exports mediacenter.media;
    exports mediacenter.scrape;
}

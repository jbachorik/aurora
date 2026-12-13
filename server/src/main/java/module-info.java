/**
 * The television server: folder listings, artwork, resume and watched state,
 * and the media files themselves over HTTP with Range support.
 */
module media.center.server {
    requires media.center.core;
    requires java.logging;
    // Fetching ffmpeg when this machine has none.
    requires java.net.http;
    requires jdk.httpserver;
    // Making photographs small enough for the television.
    requires java.desktop;
}

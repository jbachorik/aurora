/**
 * The television server: folder listings, artwork, resume and watched state,
 * and the media files themselves over HTTP with Range support.
 */
module media.center.server {
    requires media.center.core;
    requires java.logging;
    requires jdk.httpserver;
}

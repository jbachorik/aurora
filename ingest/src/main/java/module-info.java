/**
 * The ingest tool: identification, conversion with ffmpeg, and filing into the
 * library's existing folder hierarchy.
 */
module media.center.ingest {
    requires media.center.core;
    requires java.logging;
    // Asking the language model where a new title belongs.
    requires java.net.http;
}

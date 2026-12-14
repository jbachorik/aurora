// The ingest tool: takes finished downloads, works out what they are, converts
// them to what a television plays, and files them into the library's existing
// folders. ffmpeg lives here and nowhere else.
plugins {
    application
}

dependencies {
    implementation(project(":core"))
    testImplementation(testFixtures(project(":core")))
}

application {
    applicationName = "aurora-ingest"
    mainModule = "media.center.ingest"
    mainClass = "mediacenter.ingest.IngestMain"
}

// The television server: a headless HTTP head that shows the library exactly
// as the folders are on disk and serves the files a television can play as
// they are. Nothing here converts anything — that is the ingest tool's job.
plugins {
    application
}

dependencies {
    implementation(project(":core"))
    testImplementation(testFixtures(project(":core")))
}

application {
    applicationName = "aurora-tv-server"
    mainModule = "media.center.server"
    mainClass = "mediacenter.server.ServerMain"
}

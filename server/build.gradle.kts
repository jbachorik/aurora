// The television server: a headless HTTP head that shows the library exactly
// as the folders are on disk and serves the files a television can play as
// they are. Nothing here converts anything — that is the ingest tool's job.
plugins {
    application
    // nativeCompile builds a single executable with GraalVM's native-image.
    // Only that task needs GraalVM; it is found through GRAALVM_HOME.
    id("org.graalvm.buildtools.native") version "1.1.20"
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

graalvmNative {
    // GraalVM comes from GRAALVM_HOME rather than from Gradle's toolchains,
    // so the JVM build keeps its own pinned JDK and needs no GraalVM at all.
    toolchainDetection = false
    // No third-party libraries, so no shared reachability metadata to fetch.
    metadataRepository {
        enabled = false
    }
    binaries {
        named("main") {
            imageName = "aurora-tv-server"
            mainClass = "mediacenter.server.ServerMain"
            // Resources come from META-INF/native-image in the server's own
            // resources; nothing else needs declaring.
        }
    }
}

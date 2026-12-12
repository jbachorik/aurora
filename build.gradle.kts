import org.gradle.api.tasks.testing.logging.TestExceptionFormat

// ---------------------------------------------------------------------------
// What every subproject shares
//
//   core     the media model, history, settings, JSON and scraping — no UI
//   app      the JavaFX media center, and everything that packages it
//
// The heads differ in what they are; the Java release, the compiler's
// strictness and the way tests run are the same for all of them, so they are
// said once here rather than once per build file.
// ---------------------------------------------------------------------------

val javaLanguageVersion = providers.gradleProperty("javaLanguageVersion").getOrElse("25").toInt()
val applicationVersion = providers.gradleProperty("applicationVersion").getOrElse("0.1.0")

subprojects {
    apply(plugin = "java")

    group = "mediacenter"
    version = applicationVersion

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion = JavaLanguageVersion.of(javaLanguageVersion)
        }
    }

    repositories {
        mavenCentral()
    }

    dependencies {
        "testImplementation"(platform("org.junit:junit-bom:6.1.3"))
        "testImplementation"("org.junit.jupiter:junit-jupiter")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial"))
    }

    // Tests exercise plain logic and run on the classpath; there is no test
    // module descriptor and no reason to patch the module under test.
    tasks.named<JavaCompile>("compileTestJava") {
        modularity.inferModulePath = false
    }

    tasks.withType<Test>().configureEach {
        modularity.inferModulePath = false
        useJUnitPlatform()
        testLogging {
            events("failed")
            exceptionFormat = TestExceptionFormat.FULL
        }
    }
}

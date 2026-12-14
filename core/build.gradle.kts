// The part of Aurora that knows about media but not about screens: the media
// model and scanner, watched marks and history, settings, the small JSON
// reader/writer, and the scraper. The JDK is its only dependency, which is what
// lets every head — the JavaFX application, and the headless ones — carry it.
plugins {
    `java-library`
    `java-test-fixtures`
}

// Exporting packages switches on two lints that judge a module as a published
// API: a public class without a written-out constructor, and a public signature
// naming a package-private type. This module is shared between the heads of one
// application, not published, and both patterns are deliberate here.
tasks.named<JavaCompile>("compileJava") {
    options.compilerArgs.addAll(listOf("-Xlint:-missing-explicit-ctor", "-Xlint:-exports"))
}

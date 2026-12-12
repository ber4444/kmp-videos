// Convention plugins for the app's modules (issue #141). This is an included build,
// not a module: the root settings.gradle.kts pulls it in through
// `pluginManagement { includeBuild("build-logic") }`, so its plugins can be applied
// by id from any module's `plugins {}` block.

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    // The same catalog as the app, so the AGP and Kotlin Gradle plugin these
    // conventions compile against are always the versions the build applies.
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
include(":convention")

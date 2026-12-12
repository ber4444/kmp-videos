pluginManagement {
    // Convention plugins (apollo.kmp.library, apollo.android.application, ...) that
    // hold the module settings every module shares. See build-logic/.
    includeBuild("build-logic")

    repositories {
        google()
        mavenCentral()
        // Stable Compose releases are on Maven Central. The retired Compose dev
        // host no longer resolves in DNS and blocks fallback to the Plugin Portal.
        gradlePluginPortal()
    }

    // These versions duplicate gradle/libs.versions.toml, and stay duplicated:
    // pluginManagement is evaluated before the version catalog exists, so it can't
    // read it, and no convention plugin runs this early either. Bump both together.
    plugins {
        id("com.android.application") version "9.5.3"
        id("org.jetbrains.kotlin.android") version "2.4.21"
        id("org.jetbrains.kotlin.multiplatform") version "2.4.21"
        id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"
        id("org.jetbrains.compose") version "1.13.0"
    }
}

// The whole build is JDK 21: the daemon (gradle/gradle-daemon-jvm.properties) and
// `jvmToolchain(21)` in every module. On a machine that already has a 21 the daemon
// satisfies the toolchain itself and nothing is downloaded; on one that doesn't,
// Gradle auto-provisions it. Doing that without a declared toolchain repository is
// deprecated and becomes an error in Gradle 10 — this resolver is the repository.
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// One of three copies of the security floors; the other two are in build.gradle.kts.
// This one can't move to build-logic: the settings buildscript classpath is resolved
// before any included build or convention plugin is available.
buildscript {
    configurations.all {
        resolutionStrategy.eachDependency {
            when {
                // Only the 4.1 line — see the note in build.gradle.kts: forcing a 4.2.x
                // request down to 4.1.137 asks for artifacts that line never published.
                requested.group == "io.netty" ->
                    if (requested.version.orEmpty().startsWith("4.1.")) useVersion("4.1.137.Final")
                // Both flavors, each kept in its own — see the note in build.gradle.kts.
                requested.group == "com.google.guava" && requested.name == "guava" -> {
                    val version = requested.version.orEmpty()
                    if (version.endsWith("-jre")) useVersion("33.7.2-jre")
                    if (version.endsWith("-android")) useVersion("33.7.2-android")
                }
                requested.group == "org.bouncycastle" -> useVersion("1.85")
                requested.group == "org.jsoup" -> useVersion("1.23.2")
                requested.group.startsWith("com.fasterxml.jackson") -> useVersion("2.18.11")
                requested.group == "org.freemarker" -> useVersion("2.3.35")
                requested.group == "com.google.protobuf" ->
                    if (requested.name != "protobuf-bom") useVersion("3.25.5")
                requested.group == "org.apache.commons" ->
                    if (requested.name == "commons-lang3") useVersion("3.18.0")
                requested.group == "org.apache.httpcomponents" ->
                    if (requested.name == "httpclient") useVersion("4.5.14")
                requested.group == "org.bitbucket.b_c" ->
                    if (requested.name == "jose4j") useVersion("0.9.6")
                requested.group == "org.jdom" ->
                    if (requested.name == "jdom2") useVersion("2.0.6.1")
            }
        }
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "InnerCircleSquared"

// The token service is a plain JVM module and is built in a Docker image that has
// no Android SDK. Including the Android/KMP modules there fails at plugin
// resolution, long before anything is compiled, so `-PserverOnly=true` prunes them.
// See server/Dockerfile.
include(":server")
if (providers.gradleProperty("serverOnly").orNull != "true") {
    include(":androidApp")
    include(":composeApp")
    include(":mediakit")
}

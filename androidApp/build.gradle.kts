import java.util.Properties

plugins {
    // compileSdk, minSdk and the Java level: see build-logic's ApolloBuild.
    alias(libs.plugins.apollo.android.application)
    alias(libs.plugins.compose.compiler)
}

// The Play upload key lives outside the repo; `~/key.properties` points at the
// keystore so release builds carry the certificate Play expects. When it's absent
// (fresh clone, CI) release falls back to the debug key — fine for local installs,
// and Play rejects the upload rather than accepting a wrongly signed build.
val uploadKeyProperties = Properties().apply {
    val f = File(System.getProperty("user.home"), "key.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// aapt2 `--stable-ids` format, one `package:type/name = 0xPPTTEEEE` per line,
// with no comments: see the androidResources block below for why.
val stableResourceIds = file("stable-resource-ids.txt")

android {
    namespace = "com.livingpresence.inner.circle.squared"

    defaultConfig {
        applicationId = "com.livingpresence.inner.circle.squared"
        // 37 opts into Android 17's background audio hardening: a backgrounded
        // app only keeps audio if its foreground service was started while the
        // app was visible. PlaybackService is only ever started by the
        // MediaController in PlaybackConnection, from a live activity, so it
        // qualifies — but a resume path started from the background (media
        // button, PlaybackResumption) would be silenced without a sound.
        targetSdk = 37
        // The checked-in value is the floor for local builds. The
        // android-play-internal.yml workflow overrides it with -PversionCode=<highest on
        // Play + 1>, looked up at build time, so a scheduled build never collides
        // with the last upload and nobody has to bump this by hand each week.
        versionCode = providers.gradleProperty("versionCode").map(String::toInt).getOrElse(7016)
        // gradle.properties holds the local default; app-release.yml passes the release tag's
        // version (tools/release/app_version.py), so this is not bumped by hand either.
        versionName = providers.gradleProperty("appVersionName").get()
    }

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        // Discord mandates the redirect scheme `discord-<APP_ID>` for mobile deep
        // links. Generated from the same secrets.properties value the runtime
        // reads, so the manifest filter and the redirect URI cannot drift apart.
        // Placeholder must be non-empty even when unconfigured or the manifest
        // merger fails, hence the "unset" sentinel (which simply never matches).
        val discordClientIdForScheme = Properties().apply {
            val f = rootProject.file("secrets.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }.getProperty("DISCORD_CLIENT_ID", "").ifBlank { "unset" }
        manifestPlaceholders["discordRedirectScheme"] = "discord-$discordClientIdForScheme"
    }

    // Gives the media notification's small icon (Media3's
    // media3_notification_small_icon) the same resource ID in every build.
    // Android Auto remembers that icon as package + ID and asks for it again
    // after the app is updated, before the new build has posted a notification.
    // aapt2 numbers resources by what each build contains, so without the pin
    // the ID moves: build 7040 had the icon at 0x7f060058, which main's builds
    // give to id/splashscreen_icon_view, and Android Auto logged "Resource ... is
    // not a Drawable" on its next bind. Had the old ID landed on another drawable,
    // the car would have drawn the wrong icon without an error. 0x7f050058 is where
    // main's builds already put the icon, so the pin changes no ID today.
    androidResources {
        additionalParameters += listOf("--stable-ids", stableResourceIds.absolutePath)
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }


    signingConfigs {
        if (uploadKeyProperties.getProperty("storeFile") != null) {
            create("upload") {
                storeFile = File(uploadKeyProperties.getProperty("storeFile"))
                storePassword = uploadKeyProperties.getProperty("storePassword")
                keyAlias = uploadKeyProperties.getProperty("keyAlias")
                keyPassword = uploadKeyProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            // Drops resources no code path reaches — `ypf.png` (492 KB) is
            // packaged today and referenced from nowhere. R8's static reference
            // graph is the whole picture except for resources named only inside
            // an `android.resource://` URI string, which Media3 and Android Auto
            // look up by name at run time. Those go in `res/raw/keep.xml`
            // (today, the session artwork), or the shrinker removes them.
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("upload") ?: signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
}

// aapt2 reads the stable-IDs file by path, so Gradle can't see its contents:
// declare it as an input, or an edit would leave a cached resource link in place.
// aapt2 also accepts a pinned name that no build defines, and then only reserves
// the ID. If Media3 renamed its icon, the pin would stop working without a word.
// So the link fails unless every pinned resource came out at its pinned ID.
// Only the app variants' own links (process<Variant>Resources) are checked: test
// APKs don't get androidResources' parameters, and other process*Resources tasks
// (navigation resources, for one) write no symbol list.
val appResourceLinkTasks = mutableSetOf<String>()
androidComponents.onVariants { variant ->
    appResourceLinkTasks += "process${variant.name.replaceFirstChar(Char::uppercaseChar)}Resources"
}
tasks.matching { it.name in appResourceLinkTasks }.configureEach {
    inputs.file(stableResourceIds)
        .withPropertyName("stableResourceIds")
        .withPathSensitivity(PathSensitivity.NONE)
    doLast {
        val symbolList = outputs.files.files.singleOrNull { it.name == "R.txt" }
            ?: error("$name produced no R.txt to check the stable resource IDs against")
        val symbols = symbolList.readLines().toSet()
        stableResourceIds.readLines().filter(String::isNotBlank).forEach { line ->
            val (qualifiedName, id) = line.split("=").map(String::trim)
            val (type, entry) = qualifiedName.substringAfter(':').split('/')
            check("int $type $entry $id" in symbols) {
                "$type/$entry is not at $id after $name. It no longer exists, or aapt2 " +
                    "did not apply ${stableResourceIds.name}."
            }
        }
    }
}

// Build configuration read from the gitignored `secrets.properties` at the repo
// root (copy secrets.properties.example) and exposed via BuildConfig.
//
// NOTE: BuildConfig strings are plain constants in `classes.dex` — `unzip` and
// `strings` are enough to read them out of a published APK, and R8 does not
// obscure them. Nothing secret may go through here. The Soniox and Deepgram API
// keys used to, which is why the app now ships only the URL of the service that
// holds the Soniox key (see :server and TranscriptionSecrets).
val transcriptionSecrets = Properties().apply {
    val f = rootProject.file("secrets.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

androidComponents {
    onVariants { variant ->
        // Base URL of the temporary-key service, NOT a key: it mints the
        // short-lived Soniox credential each caption session connects with, so
        // nothing long-lived is compiled into the app. Empty → captions report
        // themselves unconfigured instead of connecting.
        val sonioxTokenUrl = transcriptionSecrets.getProperty("SONIOX_TOKEN_URL", "")
        variant.buildConfigFields?.put("SONIOX_TOKEN_URL", com.android.build.api.variant.BuildConfigField("String", "\"$sonioxTokenUrl\"", "Base URL of the Soniox temporary-key service"))

        // Discord OAuth client id for the landing screen's Apollo gate. Public by
        // design, but kept in the same gitignored file so a fork configures its
        // own Discord app. The guild snowflake lives in :server, which is what
        // actually checks membership.
        val discordClientId = transcriptionSecrets.getProperty("DISCORD_CLIENT_ID", "")
        variant.buildConfigFields?.put("DISCORD_CLIENT_ID", com.android.build.api.variant.BuildConfigField("String", "\"$discordClientId\"", "Discord OAuth2 client id"))

        // Logs what playback downloads, to measure a release build: see PlaybackMeter and
        // tools/meter.sh. A property rather than a build type, so that a measured build
        // differs from the shipped one in nothing else. Store builds never set it.
        val playbackMeter = providers.gradleProperty("playbackMeter").map(String::toBoolean).getOrElse(false)
        variant.buildConfigFields?.put("PLAYBACK_METER", com.android.build.api.variant.BuildConfigField("boolean", "$playbackMeter", "Whether to log what playback downloads"))

        // No STREAM_HOST or EXTRA_VIDEOS_URL field. Keeping them out of
        // secrets.properties kept them out of this repository; it never kept them
        // out of the APK, where a BuildConfig string is a readable constant in the
        // dex. :server now issues both per account, so a build carries neither and
        // a non-member is never told where the streams are. See FeedConfig.
    }
}

dependencies {
    implementation(project(":composeApp"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.ui)
    implementation(libs.compose.runtime)
    implementation(libs.compose.foundation)
    implementation("androidx.core:core-ktx:1.20.0")
    // Jetpack XR (in :composeApp) calls into the XR system extensions, which only an
    // Android XR device provides at run time. R8 needs their classes to shrink the
    // release build; Google's XR setup guide says compileOnly, because bundling them
    // with implementation breaks the app on the headset.
    compileOnly("com.android.extensions.xr:extensions-xr:1.4.0")
    debugImplementation(libs.compose.ui.tooling)
}

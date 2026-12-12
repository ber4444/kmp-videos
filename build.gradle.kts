buildscript {
    // The Android Gradle Plugin and Dokka drag vulnerable transitive libraries (netty,
    // bouncycastle, jackson, jsoup, commons-lang3, httpclient, jose4j, jdom2, protobuf,
    // freemarker) onto the plugin classpath. They surface in GitHub's dependency graph and
    // trip Dependabot alerts.
    // Force patched versions on the buildscript classpath so only fixed versions are ever resolved.
    // (Inlined rather than shared with the allprojects block below: the buildscript block is
    // evaluated before top-level script declarations exist, and before any convention plugin
    // from build-logic can be applied. settings.gradle.kts holds a third copy for the same
    // reason. To raise a floor, change every copy that lists it.)
    configurations.all {
        resolutionStrategy.eachDependency {
            when {
                // Only the 4.1 line. The pin is a security *floor* for what AGP and Dokka
                // request, and 4.2.x is already past it — but a blanket force also dragged 4.2
                // requests down to 4.1.137, asking for artifacts that line never published:
                // ktor-server-netty 3.6.0 depends on netty-codec-http3, which exists only from
                // 4.2.7 on, so resolution failed outright.
                requested.group == "io.netty" ->
                    if (requested.version.orEmpty().startsWith("4.1.")) useVersion("4.1.137.Final")
                // Guava ships two flavors on one version line, and a request has to stay in its own
                // flavor: AGP and Android Lint use the JRE artifact, while Media3 puts the Android one
                // on the app's runtime classpath (so it ships in the APK). Matching only "-jre" left
                // 33.3.1-android unpatched. 33.7.2 fixes CVE-2026-102554 in both.
                requested.group == "com.google.guava" && requested.name == "guava" -> {
                    val version = requested.version.orEmpty()
                    if (version.endsWith("-jre")) useVersion("33.7.2-jre")
                    if (version.endsWith("-android")) useVersion("33.7.2-android")
                }
                requested.group == "org.bouncycastle" -> useVersion("1.85")
                requested.group == "org.jsoup" -> useVersion("1.23.2")
                // Covers jackson-core/databind/annotations plus the dataformat, module and bom
                // artifacts, which all share one version line. Dokka 2.2.0 requests 2.15.3;
                // 2.18.11 is the newest 2.18.x and clears every open jackson advisory. (Dokka
                // <= 2.1.0 could not be forced past 2.15 — it called TypeFactory(LRUMap), removed
                // in jackson 2.16 — which is why jackson used to be excluded here.)
                requested.group.startsWith("com.fasterxml.jackson") -> useVersion("2.18.11")
                // Dokka's HTML renderer (dokka-base) pins freemarker 2.3.32 for its page
                // templates, which carries the path-traversal advisory fixed in 2.3.35.
                requested.group == "org.freemarker" -> useVersion("2.3.35")
                requested.group == "com.google.protobuf" ->
                    if (requested.name != "protobuf-bom") useVersion("3.25.5")
                requested.group == "org.apache.commons" ->
                    if (requested.name == "commons-lang3") useVersion("3.18.0")
                requested.group == "org.apache.httpcomponents" ->
                    if (requested.name == "httpclient") useVersion("4.5.14")
                // Dokka 2.2.0 pulls Apache HttpClient 5 for its analysis, and 5.5.1 /
                // 5.3.6 carry open advisories. These are the 5.x line under different
                // group ids from the httpclient 4.x above, so they need their own
                // entries — matching on "org.apache.httpcomponents" does not cover them.
                requested.group == "org.apache.httpcomponents.core5" -> useVersion("5.4.3")
                requested.group == "org.apache.httpcomponents.client5" -> useVersion("5.6.3")
                requested.group == "org.bitbucket.b_c" ->
                    if (requested.name == "jose4j") useVersion("0.9.6")
                requested.group == "org.jdom" ->
                    if (requested.name == "jdom2") useVersion("2.0.6.1")
            }
        }
    }
}

plugins {
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    // Declared here, not only in :server: the Kotlin plugin is already on the root
    // buildscript classpath via the multiplatform alias, and a versioned request
    // from a subproject cannot be version-checked against it ("already on the
    // classpath with an unknown version"). Pinning it once at the root resolves it.
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinx.serialization) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.compose.compiler) apply false
    // SDK discipline (plan.md Phase 1/6): Dokka API docs + Kover coverage gate.
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.kover) apply true
}
// The convention plugins in build-logic need no `apply false` here: they compile against
// AGP and the Kotlin Gradle plugin as compileOnly and load them from the classpath above.

// Dummy task to satisfy GitHub CodeQL Default Setup Autobuilder.
// CodeQL executes `testClasses` by default. We map this to all Kotlin compilation tasks
// so CodeQL can trace the compiler invocations without triggering native linking (which causes OOMs).
val isMac = System.getProperty("os.name").startsWith("Mac OS X")

// Force patched versions of vulnerable transitive dependencies (Dependabot alerts). The same
// libraries the AGP plugin classpath pulls in (see the buildscript block) also appear in
// AGP-injected project configurations — e.g. the Unified Test Platform, which brings in
// protobuf-java/protobuf-kotlin. Apply the override to every project configuration. Keep this
// list in sync with the buildscript block above. It stays here rather than in build-logic: a
// convention plugin would move this copy, not remove it, since both buildscript copies must stay.
fun DependencyResolveDetails.forceSecurityPatchedVersions() {
    when {
        // Only the 4.1 line — see the note in the buildscript block above.
        requested.group == "io.netty" ->
            if (requested.version.orEmpty().startsWith("4.1.")) useVersion("4.1.137.Final")
        // Both flavors, each kept in its own — see the note in the buildscript block above.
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
        requested.group == "org.apache.httpcomponents.core5" -> useVersion("5.4.3")
        requested.group == "org.apache.httpcomponents.client5" -> useVersion("5.6.3")
        requested.group == "org.bitbucket.b_c" ->
            if (requested.name == "jose4j") useVersion("0.9.6")
        requested.group == "org.jdom" ->
            if (requested.name == "jdom2") useVersion("2.0.6.1")
    }
}

allprojects {
    configurations.configureEach {
        resolutionStrategy.eachDependency { forceSecurityPatchedVersions() }
    }
    tasks.configureEach {
        if (name.contains("Ios", ignoreCase = true) && !isMac) {
            enabled = false
        }
    }
}

// Kotlin/Wasm's browser toolchain pins a vulnerable `ws` (8.20.1, 8.21.0) in
// kotlin-js-store/wasm/yarn.lock. Force a patched version via a Yarn resolution so the
// regenerated lockfile records it (Dependabot npm alerts). 8.23.0 fixes the unbounded
// automatic-pong memory exhaustion (CVE-2026-140009); 8.23.1 is the newest 8.x.
plugins.withType<org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnPlugin> {
    the<org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnRootExtension>().resolution("ws", "8.23.1")
}

tasks.register("testClasses") {
    // Inspect registered names without realizing every task. AGP's unrelated
    // Compose Preview tasks require Android resources in unit tests when configured.
    subprojects.forEach { subproject ->
        val tasks = subproject.tasks
        dependsOn(tasks.names.filter { name ->
            name == "testClasses" || (name.startsWith("compile") && name.contains("Kotlin"))
        }.map { tasks.named(it) })
    }
}

plugins {
    `kotlin-dsl`
}

kotlin {
    // Same JDK as the rest of the build; see ApolloBuild.JDK.
    jvmToolchain(21)
}

dependencies {
    // compileOnly, not implementation: the root build.gradle.kts already puts AGP and
    // the Kotlin Gradle plugin on the build classpath (`apply false`), and the modules
    // that apply these conventions load them from there. Shipping a second copy with
    // the conventions would load the same plugin classes twice, in two class loaders.
    compileOnly(libs.android.gradlePlugin)
    compileOnly(libs.kotlin.gradlePlugin)
}

gradlePlugin {
    plugins {
        register("kmpLibrary") {
            id = "apollo.kmp.library"
            implementationClass = "KmpLibraryConventionPlugin"
        }
        register("androidApplication") {
            id = "apollo.android.application"
            implementationClass = "AndroidApplicationConventionPlugin"
        }
        register("explicitApi") {
            id = "apollo.explicit.api"
            implementationClass = "ExplicitApiConventionPlugin"
        }
        register("kotlinJvm") {
            id = "apollo.kotlin.jvm"
            implementationClass = "KotlinJvmConventionPlugin"
        }
    }
}

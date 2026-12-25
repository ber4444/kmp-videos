import org.gradle.api.JavaVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/**
 * The settings every module shares, held once. Each one used to be repeated in
 * every module's build script, and they had to be changed together.
 *
 * Copies that can't come here, because Gradle reads them before any convention
 * plugin runs or outside Gradle altogether:
 * - JDK 21: `gradle/gradle-daemon-jvm.properties` (regenerate with
 *   `./gradlew updateDaemonJvm --jvm-version=21`), every `setup-java` step in
 *   `.github/workflows/` (the store release workflows included), the
 *   `JAVA_HOME_21_arm64` that the `ios` job and `ios-testflight.yml` take there,
 *   the `server/Dockerfile` base images, and this build's own `jvmToolchain` in
 *   `build-logic/convention/build.gradle.kts`.
 * - iOS deploys to 16.0, set in `iosApp/project.yml`.
 */
internal object ApolloBuild {
    /** The one JDK the whole build uses; raise it with the copies listed above. */
    const val JDK: Int = 21
    val JAVA_VERSION: JavaVersion = JavaVersion.VERSION_21
    val JVM_TARGET: JvmTarget = JvmTarget.JVM_21

    /**
     * 24 (Android 7.0), not 23: androidx.work 2.12.0, and androidx in general, no
     * longer supports Marshmallow, and the manifest merger refuses the mismatch.
     */
    const val MIN_SDK: Int = 24

    /**
     * 37.2, not plain 37 (which is 37.0): androidx.compose 1.13.0 ships AAR
     * metadata declaring minCompileSdk 37.1, and checkAarMetadata fails the build
     * against the .0 platform. A minor platform only adds APIs, so this widens what
     * compiles and changes no runtime behavior. CI's `sdkmanager` step installs
     * `platforms;android-37.2`; move it with these.
     */
    const val COMPILE_SDK: Int = 37
    const val COMPILE_SDK_MINOR: Int = 2
}

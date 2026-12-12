import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * The Android application module (`:androidApp`): compileSdk, minSdk and the Java
 * level, the same values as the KMP libraries it depends on. `targetSdk` stays in
 * the module, because only the app has one and its comment explains the behavior
 * it opts into.
 */
class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.apply("com.android.application")

        extensions.configure<ApplicationExtension> {
            compileSdk {
                version = release(ApolloBuild.COMPILE_SDK) {
                    minorApiLevel = ApolloBuild.COMPILE_SDK_MINOR
                }
            }
            defaultConfig {
                minSdk = ApolloBuild.MIN_SDK
            }
            // AGP 9's built-in Kotlin takes its jvmTarget from targetCompatibility.
            compileOptions {
                sourceCompatibility = ApolloBuild.JAVA_VERSION
                targetCompatibility = ApolloBuild.JAVA_VERSION
            }
        }
    }
}

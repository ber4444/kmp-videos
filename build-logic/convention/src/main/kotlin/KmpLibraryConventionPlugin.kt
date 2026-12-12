import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/**
 * A Kotlin Multiplatform library with an Android target (`:composeApp`,
 * `:mediakit`): JDK 21, minSdk and compileSdk. The module's own `android {}`
 * block still sets what differs per module, such as `namespace` and the host test
 * setup.
 */
class KmpLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        // AGP's KMP library plugin first, then Kotlin Multiplatform: the order the
        // modules applied them in before the conventions existed.
        pluginManager.apply("com.android.kotlin.multiplatform.library")
        pluginManager.apply("org.jetbrains.kotlin.multiplatform")

        extensions.configure<KotlinMultiplatformExtension> {
            // Pins compilation to the build's JDK, so the bytecode a module emits
            // doesn't follow whatever JVM the Gradle daemon runs on. When the
            // daemon was on 25, :mediakit's bare `jvm()` target compiled with it
            // and `jvmApiBuild` failed with "Unsupported class file major version
            // 69": binary-compatibility-validator's ASM couldn't read Java 25
            // classes. The `jvmTarget` below only covers the Android target.
            jvmToolchain(ApolloBuild.JDK)

            extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
                // The KMP android block has no compileSdkMinor property, so the
                // minor version goes through the compileSdk spec.
                compileSdk {
                    version = release(ApolloBuild.COMPILE_SDK) {
                        minorApiLevel = ApolloBuild.COMPILE_SDK_MINOR
                    }
                }
                minSdk = ApolloBuild.MIN_SDK
                compilerOptions {
                    jvmTarget.set(ApolloBuild.JVM_TARGET)
                }
            }
        }
    }
}

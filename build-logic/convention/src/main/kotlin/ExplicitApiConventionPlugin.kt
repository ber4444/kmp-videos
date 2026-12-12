import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/**
 * Explicit API mode for a Kotlin Multiplatform module: every declaration has to
 * state its visibility, or the build fails. CLAUDE.md's "Explicit API mode"
 * section says what is public in each module that applies it, and why.
 */
class ExplicitApiConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
            extensions.configure<KotlinMultiplatformExtension> {
                explicitApi()
            }
        }
    }
}

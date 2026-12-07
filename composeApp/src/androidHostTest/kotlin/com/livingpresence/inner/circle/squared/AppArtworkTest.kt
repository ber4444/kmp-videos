package com.livingpresence.inner.circle.squared

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [APP_ARTWORK_URI] names a resource of the host app in a string, so no compiler or linter
 * checks it. These tests read `:androidApp`'s resource sources, where that name has to
 * resolve.
 *
 * Media3 (`RawResourceDataSource`) opens the resource with `Resources.openRawResourceFd`
 * and decodes the bytes as a bitmap, and Android Auto loads browse-row icons from the same
 * URI. That fails for an XML file in any qualifier the device can pick, which is how
 * `mipmap/ic_launcher` (an adaptive icon on API 26+) left the notification without
 * artwork. It also fails for a resource the release build's shrinker removed.
 *
 * Robolectric is here for `android.net.Uri`, which the plain JVM stubs out.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppArtworkTest {

    /** `:androidApp/src/main/res`, found from the test's working directory upward. */
    private val hostRes: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "androidApp/src/main/res") }
        .firstOrNull { it.isDirectory }
        ?: error("androidApp/src/main/res not found above ${File("").absolutePath}")

    private val type: String get() = APP_ARTWORK_URI.pathSegments[0]
    private val name: String get() = APP_ARTWORK_URI.pathSegments[1]

    @Test
    fun `the artwork URI names an app resource by type and name`() {
        assertEquals("android.resource", APP_ARTWORK_URI.scheme)
        assertEquals("com.livingpresence.inner.circle.squared", APP_ARTWORK_URI.authority)
        assertEquals(2, APP_ARTWORK_URI.pathSegments.size, "expected <type>/<name>: $APP_ARTWORK_URI")
    }

    @Test
    fun `every file the artwork can resolve to is a raster image`() {
        val files = hostRes.listFiles { dir -> dir.isDirectory && (dir.name == type || dir.name.startsWith("$type-")) }
            .orEmpty()
            .flatMap { dir -> dir.listFiles { file -> file.nameWithoutExtension == name }.orEmpty().asList() }
        assertTrue(files.isNotEmpty(), "no $type/$name under $hostRes")
        val notRaster = files.filter { it.extension.lowercase() !in RASTER_EXTENSIONS }
        assertTrue(
            notRaster.isEmpty(),
            "$type/$name must be a raster image in every qualifier; these aren't: " +
                notRaster.joinToString { it.relativeTo(hostRes).path },
        )
    }

    @Test
    fun `the resource shrinker keeps the artwork`() {
        val keepFile = File(hostRes, "raw/keep.xml")
        assertTrue(keepFile.isFile, "missing $keepFile")
        val kept = Regex("""tools:keep="([^"]*)"""").find(keepFile.readText())
            ?.groupValues?.get(1)
            ?.split(',')
            ?.map(String::trim)
            .orEmpty()
        assertTrue("@$type/$name" in kept, "res/raw/keep.xml keeps $kept, not @$type/$name")
    }

    private companion object {
        /** What `openRawResourceFd` can open (aapt2 stores these uncompressed) and BitmapFactory decodes. */
        val RASTER_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
    }
}

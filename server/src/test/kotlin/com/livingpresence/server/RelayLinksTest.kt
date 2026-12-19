package com.livingpresence.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val STREAM = "live/event15"

class RelayLinksTest {

    private val links = RelayLinks("secret")

    @Test
    fun everySignedNameLeadsBackToTheSourcesOwn() {
        listOf("0", "1", "280133895", "2140209899", "999999999999999999").forEach { number ->
            listOf("chunklist_w${number}_DVR.m3u8", "media_w${number}_DVR_2393.ts", "media_w$number.aac").forEach { name ->
                val signed = links.sign(name, STREAM)

                assertNotEquals(name, signed)
                assertEquals(name, links.original(signed, STREAM))
            }
        }
    }

    @Test
    fun onlyTheNumbersInAPlaylistChange() {
        val playlist = "#EXTM3U\n#EXTINF:2.002,\nmedia_w7_DVR_0.ts\n#EXTINF:2.002,\nmedia_w7_DVR_1.ts\n#EXT-X-ENDLIST\n"

        val signed = links.sign(playlist, STREAM)

        assertEquals(playlist, signed.replace(Regex("_w[0-9a-z]+_"), "_w7_"))
        assertEquals(1, Regex("_w[0-9a-z]+_").findAll(signed).map { it.value }.distinct().count())
    }

    /** A playlist names some 2,400 segments, and nothing plays until it has loaded. */
    @Test
    fun aSignedNameIsAtMostThreeCharactersLonger() {
        listOf("280133895", "1260924903", "2147483647").forEach { number ->
            val name = "media_w${number}_DVR_0.ts"

            assertTrue(links.sign(name, STREAM).length <= name.length + 3, number)
        }
    }

    @Test
    fun aNameIsGoodForItsOwnStreamAndSecretOnly() {
        val signed = links.sign("media_w280133895_DVR_0.ts", STREAM)

        assertNull(links.original(signed, "live/event16"))
        assertNull(RelayLinks("another secret").original(signed, STREAM))
        assertEquals("media_w280133895_DVR_0.ts", RelayLinks("secret").original(signed, STREAM))
    }
}

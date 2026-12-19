package com.livingpresence.server

import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signs the file names in a relayed playlist, so that the relay serves only names
 * it has handed out.
 *
 * Wowza puts a new random number into the names each time it is asked for a
 * playlist (`chunklist_w1260924903_DVR.m3u8`, `media_w1260924903_DVR_0.ts`), and
 * never checks it: any other number or word, or none, gets the same video. So the
 * check has to be here. [sign] replaces the number with a code that holds it and a
 * signature, and [original] turns a signed name back into Wowza's.
 *
 * This is not access control. Concerts are public, and anyone can ask for a
 * playlist and get signed names. It keeps the relay to the files that its own
 * playlists name.
 *
 * - **Nothing is stored and nothing expires.** A player goes on using a playlist
 *   for as long as a concert is open, and loads it again after a long dropout. Its
 *   names have to work on either machine, and after a restart or a deploy.
 * - **The code is short**, two or three characters longer than the number. A
 *   concert's playlist names some 2,400 segments and is loaded in full before
 *   anything plays, so each extra character slows the start on a weak connection.
 */
internal class RelayLinks(secret: String) {

    // Its own key, so that nothing signed here says anything about the secret or
    // can stand in for something else made from it.
    private val key = SecretKeySpec(hmac(SecretKeySpec(secret.toByteArray(), HMAC), "concert relay links"), HMAC)

    /** [playlist] with the number in every file name signed for [stream]. */
    fun sign(playlist: String, stream: String): String {
        // One playlist repeats one number in every name.
        val codes = mutableMapOf<String, String>()
        return NUMBER.replace(playlist) { match ->
            "_w" + codes.getOrPut(match.groupValues[1]) { code(match.groupValues[1].toLong(), stream) }
        }
    }

    /** Wowza's own name for [name], or null when [name] was not signed for [stream]. */
    fun original(name: String, stream: String): String? {
        val match = CODE.find(name) ?: return null
        val code = match.groupValues[1]
        val number = code.dropLast(SIGNATURE_LENGTH).toLongOrNull(RADIX) ?: return null
        if (!MessageDigest.isEqual(code.toByteArray(), code(number, stream).toByteArray())) return null
        return name.replaceRange(match.range, "_w$number")
    }

    /** Whether [name] has the place where Wowza's number goes, whatever is in it. */
    fun isNumbered(name: String): Boolean = CODE.containsMatchIn(name)

    private fun code(number: Long, stream: String): String {
        val digest = ByteBuffer.wrap(hmac(key, "$stream $number")).long
        val signature = java.lang.Long.remainderUnsigned(digest, SIGNATURES).toString(RADIX)
        return number.toString(RADIX) + signature.padStart(SIGNATURE_LENGTH, '0')
    }

    private fun hmac(key: SecretKeySpec, text: String): ByteArray =
        Mac.getInstance(HMAC).run {
            init(key)
            doFinal(text.toByteArray())
        }

    private companion object {
        const val HMAC = "HmacSHA256"
        const val RADIX = 36

        /** About 2 billion signatures: over a year of guessing for one caller, at the relay's rate limit. */
        const val SIGNATURE_LENGTH = 6
        const val SIGNATURES = 36L * 36 * 36 * 36 * 36 * 36

        val NUMBER = Regex("""_w(\d{1,18})(?=[_.])""")
        val CODE = Regex("""_w([A-Za-z0-9]*)(?=[_.])""")
    }
}

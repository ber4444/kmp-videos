package com.livingpresence.inner.circle.squared.transcription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Soniox refuses a key sent only in the first message from 15 January 2027, and refuses one sent
 * in both the header and the protocols list today. Either mistake means no captions at all.
 */
class SonioxHandshakeTest {

    @Test
    fun theKeyTravelsWithTheConnectionAndNotInTheConfig() = runTest {
        val transport = RecordingTransport()
        val client = SonioxClient(apiKey = { "a-key" }, transportFactory = { transport })
        client.start()
        val handshake = transport.handshake.await()
        client.stop()

        assertEquals(mapOf("Authorization" to "Bearer a-key"), handshake.headers)
        assertEquals(listOf("soniox-api-key", "a-key"), handshake.subprotocols)
        val config = Json.parseToJsonElement(handshake.firstMessage).jsonObject
        assertEquals("stt-rt-v6", config.getValue("model").jsonPrimitive.content)
        assertFalse("api_key" in config)
    }

    @Test
    fun aTransportThatCanSetHeadersSendsTheKeyOnlyOnce() {
        val auth = mapOf("Authorization" to "Bearer a-key")
        assertEquals(auth, nativeHandshakeHeaders(auth, listOf("soniox-api-key", "a-key")))
    }

    @Test
    fun subprotocolsAreOfferedWhenThereAreNoHeaders() {
        assertEquals(
            mapOf("Sec-WebSocket-Protocol" to "token, a-key"),
            nativeHandshakeHeaders(emptyMap(), listOf("token", "a-key")),
        )
    }
}

private class Handshake(
    val subprotocols: List<String>,
    val headers: Map<String, String>,
    val firstMessage: String,
)

/** Records how a session opens, then holds it open until the client stops. */
private class RecordingTransport : WsTransport {
    val handshake = CompletableDeferred<Handshake>()

    override suspend fun run(
        url: String,
        subprotocols: List<String>,
        headers: Map<String, String>,
        onText: (String) -> Unit,
        session: suspend CoroutineScope.(WsSession) -> Unit,
    ): String? = coroutineScope {
        session(object : WsSession {
            override suspend fun sendBinary(bytes: ByteArray) = Unit
            override suspend fun sendText(text: String) {
                handshake.complete(Handshake(subprotocols, headers, text))
            }
            override suspend fun close() = Unit
        })
        awaitCancellation()
    }
}

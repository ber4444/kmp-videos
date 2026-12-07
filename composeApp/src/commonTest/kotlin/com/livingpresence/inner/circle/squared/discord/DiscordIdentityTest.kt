package com.livingpresence.inner.circle.squared.discord

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiscordIdentityTest {

    @AfterTest
    fun tearDown() {
        DiscordIdentity.clear()
    }

    /** Android Auto's Downloads folder follows this to drop members' downloads at sign-out. */
    @Test
    fun connectedFollowsTheTokenThroughSignInAndSignOut() {
        DiscordIdentity.clear()
        assertFalse(DiscordIdentity.connected.value)

        DiscordIdentity.remember("access-token")
        assertTrue(DiscordIdentity.connected.value)
        assertTrue(DiscordIdentity.isConnected)

        DiscordIdentity.clear()
        assertFalse(DiscordIdentity.connected.value)
        assertFalse(DiscordIdentity.isConnected)
    }
}

package app.brix.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TwitchIntegrationTest {

    private val sanitized = TwitchIntegration(
        userId = "42",
        login = "streamer",
        grantedScopes = listOf(TwitchIntegration.SCOPE_BROADCAST),
    )

    @Test
    fun `settings without tokens do not count as logged in`() {
        assertFalse(sanitized.loggedIn)
        val chat = ChatSettings(twitchFromAccount = true, twitchChannel = "manual")
        assertEquals("manual", chat.twitchChannelFor(sanitized))
    }

    @Test
    fun `tokens from the vault restore login and account channel`() {
        val full = sanitized.withTokens(access = "a", refresh = "r", expiresAtMs = 100)

        assertTrue(full.loggedIn)
        val chat = ChatSettings(twitchFromAccount = true, twitchChannel = "manual")
        assertEquals("streamer", chat.twitchChannelFor(full))
    }
}

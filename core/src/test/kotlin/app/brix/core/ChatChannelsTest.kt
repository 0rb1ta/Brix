package app.brix.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatChannelsTest {

    private val loggedInTwitch = TwitchIntegration(login = "mark", userId = "1", refreshToken = "r")
    private val loggedInKick = KickIntegration(login = "mark", userId = "1", refreshToken = "r")

    @Test
    fun `вошли — читаем канал аккаунта, даже если поле пустое`() {
        val chat = ChatSettings(twitchChannel = "", kickChannel = "")

        assertEquals("mark", chat.twitchChannelFor(loggedInTwitch))
        assertEquals("mark", chat.kickChannelFor(loggedInKick))
    }

    @Test
    fun `выключенная привязка возвращает поле`() {
        val chat = ChatSettings(
            twitchChannel = "other",
            kickChannel = "otherkick",
            twitchFromAccount = false,
            kickFromAccount = false,
        )

        assertEquals("other", chat.twitchChannelFor(loggedInTwitch))
        assertEquals("otherkick", chat.kickChannelFor(loggedInKick))
    }

    @Test
    fun `без входа остаётся поле`() {
        val chat = ChatSettings(twitchChannel = "typed", kickChannel = "typedkick")

        assertEquals("typed", chat.twitchChannelFor(TwitchIntegration()))
        assertEquals("typedkick", chat.kickChannelFor(KickIntegration()))
    }

    @Test
    fun `пустой логин в аккаунте не гасит чат`() {
        val chat = ChatSettings(twitchChannel = "typed")

        assertEquals(
            "typed",
            chat.twitchChannelFor(TwitchIntegration(userId = "1", refreshToken = "r", login = "")),
        )
    }
}

package app.brix.streaming.twitch

import app.brix.core.TwitchIntegration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TwitchDeviceFlowTest {

    private fun body(r: Request): String = Buffer().also { r.body?.writeTo(it) }.readUtf8()

    private val deviceReply =
        """{"device_code":"d1","user_code":"ABCD","verification_uri":"https://example.test/device","expires_in":60,"interval":5}"""
    private val tokensReply =
        """{"access_token":"at","refresh_token":"rt","expires_in":3600,"scope":["bits:read"]}"""
    private val validateReply =
        """{"login":"mark","user_id":"42","scopes":["bits:read","channel:manage:broadcast"]}"""

    @Test
    fun `успешный вход по коду сохраняет токены и права и возвращает Idle`() = runTest {
        var stored = TwitchIntegration(wantStreamKey = true)
        val writes = mutableListOf<TwitchIntegration>()
        var deviceForm = ""
        val pollTimes = mutableListOf<Long>()
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/device") -> {
                    deviceForm = body(r)
                    HttpReply(200, deviceReply)
                }
                r.url.encodedPath.endsWith("/token") && body(r).contains("device_code=") -> {
                    pollTimes += testScheduler.currentTime
                    if (pollTimes.size == 1) {
                        HttpReply(400, """{"message":"authorization_pending"}""")
                    } else {
                        HttpReply(200, tokensReply)
                    }
                }
                r.url.encodedPath.endsWith("/validate") -> {
                    assertEquals("OAuth at", r.header("Authorization"))
                    HttpReply(200, validateReply)
                }
                else -> null
            }
        }
        val session = TwitchSession(
            this,
            { stored },
            { stored = it; writes += it },
            TwitchApi("cid", http),
            now = { testScheduler.currentTime },
        )
        session.startLogin()
        runCurrent()
        assertEquals(
            TwitchLoginState.WaitingForUser("ABCD", "https://example.test/device"),
            session.login.value,
        )
        val scopesValue = deviceForm
            .split("&")
            .first { it.startsWith("scopes=") }
            .substringAfter("=")
        val requestedScopes = java.net.URLDecoder.decode(scopesValue, Charsets.UTF_8).split(" ")
        assertEquals(TwitchIntegration(wantStreamKey = true).wantedScopes(), requestedScopes)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(5_000L), pollTimes)
        assertTrue(session.login.value is TwitchLoginState.WaitingForUser)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(5_000L, 10_000L), pollTimes)
        assertEquals(TwitchLoginState.Idle, session.login.value)
        assertEquals(1, writes.size)
        assertTrue(stored.loggedIn)
        assertEquals("at", stored.accessToken)
        assertEquals("rt", stored.refreshToken)
        assertEquals("42", stored.userId)
        assertEquals("mark", stored.login)
        assertEquals(listOf("bits:read", "channel:manage:broadcast"), stored.grantedScopes)
        assertEquals(10_000L + 3_600_000L, stored.expiresAtMs)
    }

    @Test
    fun `slow_down увеличивает интервал опроса`() = runTest {
        var stored = TwitchIntegration()
        val pollTimes = mutableListOf<Long>()
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/device") -> HttpReply(
                    200,
                    """{"device_code":"d1","user_code":"ABCD","verification_uri":"https://example.test/device","expires_in":60,"interval":1}""",
                )
                r.url.encodedPath.endsWith("/token") -> {
                    pollTimes += testScheduler.currentTime
                    if (pollTimes.size == 1) {
                        HttpReply(400, """{"message":"slow_down"}""")
                    } else {
                        HttpReply(200, tokensReply)
                    }
                }
                r.url.encodedPath.endsWith("/validate") -> HttpReply(200, validateReply)
                else -> null
            }
        }
        val session = TwitchSession(
            this,
            { stored },
            { stored = it },
            TwitchApi("cid", http),
            now = { testScheduler.currentTime },
        )
        session.startLogin()
        runCurrent()

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(1_000L), pollTimes)

        advanceTimeBy(4_000)
        runCurrent()
        assertEquals("после slow_down интервал 6 с, а не 1", listOf(1_000L), pollTimes)

        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf(1_000L, 7_000L), pollTimes)
        assertEquals(TwitchLoginState.Idle, session.login.value)
    }

    @Test
    fun `expired_token переводит вход в Expired`() = runTest {
        var stored = TwitchIntegration()
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/device") -> HttpReply(200, deviceReply)
                r.url.encodedPath.endsWith("/token") ->
                    HttpReply(400, """{"message":"expired_token"}""")
                else -> null
            }
        }
        val session = TwitchSession(
            this,
            { stored },
            { stored = it },
            TwitchApi("cid", http),
            now = { testScheduler.currentTime },
        )
        session.startLogin()
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(TwitchLoginState.Expired, session.login.value)
    }

    @Test
    fun `по истечении срока device-кода вход становится Expired`() = runTest {
        var stored = TwitchIntegration()
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/device") -> HttpReply(
                    200,
                    """{"device_code":"d1","user_code":"ABCD","verification_uri":"https://example.test/device","expires_in":1,"interval":1}""",
                )
                r.url.encodedPath.endsWith("/token") ->
                    HttpReply(400, """{"message":"authorization_pending"}""")
                else -> null
            }
        }
        val session = TwitchSession(
            this,
            { stored },
            { stored = it },
            TwitchApi("cid", http),
            now = { testScheduler.currentTime },
        )
        session.startLogin()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(TwitchLoginState.Expired, session.login.value)
    }

    @Test
    fun `отказ device endpoint даёт понятную ошибку`() = runTest {
        var stored = TwitchIntegration()
        val session = TwitchSession(
            this,
            { stored },
            { stored = it },
            TwitchApi("cid", TwitchHttp { HttpReply(500, "") }),
            now = { testScheduler.currentTime },
        )
        session.startLogin()
        runCurrent()
        assertEquals(TwitchLoginState.Error("device"), session.login.value)
    }

    @Test
    fun `сетевой отказ опроса даёт Error и не сохраняет вход`() = runTest {
        var stored = TwitchIntegration()
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/device") -> HttpReply(200, deviceReply)
                r.url.encodedPath.endsWith("/token") -> null
                else -> null
            }
        }
        val session = TwitchSession(
            this,
            { stored },
            { stored = it },
            TwitchApi("cid", http),
            now = { testScheduler.currentTime },
        )
        session.startLogin()
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(TwitchLoginState.Error("network"), session.login.value)
        assertFalse(stored.loggedIn)
    }

    @Test
    fun `провал validate при входе по коду даёт Error`() = runTest {
        var stored = TwitchIntegration()
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/device") -> HttpReply(200, deviceReply)
                r.url.encodedPath.endsWith("/token") -> HttpReply(200, tokensReply)
                r.url.encodedPath.endsWith("/validate") ->
                    HttpReply(401, """{"message":"Invalid access token"}""")
                else -> null
            }
        }
        val session = TwitchSession(
            this,
            { stored },
            { stored = it },
            TwitchApi("cid", http),
            now = { testScheduler.currentTime },
        )
        session.startLogin()
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(TwitchLoginState.Error("validate"), session.login.value)
        assertFalse(stored.loggedIn)
    }

    @Test
    fun `cancelLogin останавливает опрос`() = runTest {
        var stored = TwitchIntegration()
        val pollTimes = mutableListOf<Long>()
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/device") -> HttpReply(
                    200,
                    """{"device_code":"d1","user_code":"ABCD","verification_uri":"https://example.test/device","expires_in":60,"interval":1}""",
                )
                r.url.encodedPath.endsWith("/token") -> {
                    pollTimes += testScheduler.currentTime
                    HttpReply(400, """{"message":"authorization_pending"}""")
                }
                else -> null
            }
        }
        val session = TwitchSession(
            this,
            { stored },
            { stored = it },
            TwitchApi("cid", http),
            now = { testScheduler.currentTime },
        )
        session.startLogin()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, pollTimes.size)

        session.cancelLogin()
        runCurrent()
        assertEquals(TwitchLoginState.Idle, session.login.value)

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals("после отмены опрос не продолжается", 1, pollTimes.size)
    }
}

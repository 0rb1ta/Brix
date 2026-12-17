package app.brix.streaming.kick

import app.brix.core.KickIntegration
import app.brix.streaming.twitch.HttpReply
import app.brix.streaming.twitch.TwitchHttp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KickSessionTest {

    private val cfg = KickIntegration(clientId = "cid", clientSecret = "sec", wantStreamKey = true)

    private fun loggedIn(): KickIntegration = cfg.copy(
        accessToken = "old",
        refreshToken = "r1",
        expiresAtMs = 10_000_000L,
        userId = "676",
        login = "me",
    )

    private suspend fun TestScope.completeLoginAfterCallback(
        stored: () -> KickIntegration,
        write: (KickIntegration) -> Unit,
        http: TwitchHttp,
        code: String? = "code",
    ): KickSession {
        val callback = CompletableDeferred<OAuthCallback?>()
        val session = KickSession(this, stored, write, http, now = { 0L }, receive = { callback.await() })
        session.startLogin("ok")
        advanceUntilIdle()
        val url = (session.login.value as KickLoginState.WaitingForBrowser).url.toHttpUrl()
        callback.complete(OAuthCallback(code, url.queryParameter("state"), null))
        advanceUntilIdle()
        return session
    }

    @Test
    fun `возврат из браузера — обмен кода с секретом и PKCE, затем канал`() = runTest {
        var stored = cfg
        val callback = CompletableDeferred<OAuthCallback?>()
        val bodies = mutableListOf<String>()
        val http = TwitchHttp { r ->
            when (r.url.toString()) {
                KickOAuth.TOKEN -> {
                    bodies += Buffer().also { r.body!!.writeTo(it) }.readUtf8()
                    HttpReply(200, """{"access_token":"a","refresh_token":"r","expires_in":3600,"scope":"user:read channel:read streamkey:read"}""")
                }
                KickOAuth.CHANNELS -> HttpReply(
                    200,
                    """{"data":[{"broadcaster_user_id":676,"slug":"me","stream":{"url":"rtmps://x/app/","key":"k"}}]}""",
                )
                else -> null
            }
        }
        val session = KickSession(this, { stored }, { stored = it }, http, now = { 0L }, receive = { callback.await() })
        session.startLogin("ok")
        advanceUntilIdle()
        val url = (session.login.value as KickLoginState.WaitingForBrowser).url.toHttpUrl()
        callback.complete(OAuthCallback("code1", url.queryParameter("state"), null))
        advanceUntilIdle()

        assertTrue(stored.loggedIn)
        assertEquals("me", stored.login)
        assertEquals("676", stored.userId)
        val body = bodies.single()
        assertTrue(body.contains("client_secret=sec"))
        assertTrue(body.contains("code_verifier="))
        assertTrue(body.contains("code=code1"))
        assertEquals(KickStreamTarget("rtmps://x/app/", "k"), session.streamTarget())
    }

    @Test
    fun `чужой state — вход отклоняется`() = runTest {
        var stored = cfg
        val session = KickSession(
            this, { stored }, { stored = it },
            http = { null }, now = { 0L },
            receive = { OAuthCallback("code", "forged", null) },
        )
        session.startLogin("ok")
        advanceUntilIdle()
        assertFalse(stored.loggedIn)
        assertEquals(KickLoginState.Error("state"), session.login.value)
    }

    @Test
    fun `разбор строки запроса на локальный адрес`() {
        assertEquals(
            OAuthCallback("abc", "s1", null),
            LoopbackReceiver.parseRequestLine("GET /callback?code=abc&state=s1 HTTP/1.1"),
        )
        assertNull(LoopbackReceiver.parseRequestLine("GET /favicon.ico HTTP/1.1"))
        assertNull(LoopbackReceiver.parseRequestLine("POST /callback HTTP/1.1"))
        // Аудит 23.09: голый заход на /callback не должен завершать приём.
        assertNull(LoopbackReceiver.parseRequestLine("GET /callback HTTP/1.1"))
        assertEquals(
            OAuthCallback(null, "s1", "access_denied"),
            LoopbackReceiver.parseRequestLine("GET /callback?error=access_denied&state=s1 HTTP/1.1"),
        )
    }

    @Test
    fun `без client id или секрета вход не запускается`() = runTest {
        var stored = KickIntegration()
        var receiveCalls = 0
        val session = KickSession(
            this,
            { stored },
            { stored = it },
            http = { null },
            now = { 0L },
            receive = {
                receiveCalls++
                null
            },
        )

        session.startLogin("ok")
        advanceUntilIdle()

        assertEquals(KickLoginState.Idle, session.login.value)
        assertEquals(0, receiveCalls)
    }

    @Test
    fun `таймаут callback — Error timeout`() = runTest {
        var stored = cfg
        val session = KickSession(
            this,
            { stored },
            { stored = it },
            http = { null },
            now = { 0L },
            receive = { null },
        )

        session.startLogin("ok")
        advanceUntilIdle()

        assertEquals(KickLoginState.Error("timeout"), session.login.value)
        assertFalse(stored.loggedIn)
    }

    @Test
    fun `ошибка в callback — Error с причиной`() = runTest {
        var stored = cfg
        val session = KickSession(
            this,
            { stored },
            { stored = it },
            http = { null },
            now = { 0L },
            receive = { OAuthCallback(null, "s", "access_denied") },
        )

        session.startLogin("ok")
        advanceUntilIdle()

        assertEquals(KickLoginState.Error("access_denied"), session.login.value)
        assertFalse(stored.loggedIn)
    }

    @Test
    fun `без code при верном state — Error state`() = runTest {
        var stored = cfg
        val session = completeLoginAfterCallback({ stored }, { stored = it }, http = { null }, code = null)

        assertEquals(KickLoginState.Error("state"), session.login.value)
        assertFalse(stored.loggedIn)
    }

    @Test
    fun `отказ обмена кода — понятная ошибка без сохранения входа`() = runTest {
        for (kind in listOf("network", "500", "json")) {
            var stored = cfg
            val http = TwitchHttp { _ ->
                when (kind) {
                    "network" -> null
                    "500" -> HttpReply(500, "")
                    else -> HttpReply(200, "not json")
                }
            }
            val expected = when (kind) {
                "network" -> "token network"
                "500" -> "token 500"
                else -> "token 200"
            }
            val session = completeLoginAfterCallback({ stored }, { stored = it }, http)

            assertEquals(KickLoginState.Error(expected), session.login.value)
            assertFalse(stored.loggedIn)
        }
    }

    @Test
    fun `истёкший токен обновляется до запроса`() = runTest {
        var stored = loggedIn().copy(expiresAtMs = 0)
        var tokenCalls = 0
        val http = TwitchHttp { r ->
            when (r.url.toString()) {
                KickOAuth.TOKEN -> {
                    tokenCalls++
                    HttpReply(200, """{"access_token":"new","refresh_token":"r2","expires_in":3600}""")
                }
                KickOAuth.CHANNELS -> {
                    assertEquals("Bearer new", r.header("Authorization"))
                    HttpReply(
                        200,
                        """{"data":[{"broadcaster_user_id":676,"slug":"me","stream":{"url":"rtmps://x/app/","key":"k"}}]}""",
                    )
                }
                else -> null
            }
        }
        val session = KickSession(this, { stored }, { stored = it }, http, now = { 1_000L })

        assertEquals(KickStreamTarget("rtmps://x/app/", "k"), session.streamTarget())

        assertEquals(1, tokenCalls)
        assertEquals("r2", stored.refreshToken)
        assertEquals("new", stored.accessToken)
    }

    @Test
    fun `401 при запросе канала обновляет токен и повторяет запрос`() = runTest {
        var stored = loggedIn()
        var tokenCalls = 0
        var channelCalls = 0
        val http = TwitchHttp { r ->
            when (r.url.toString()) {
                KickOAuth.TOKEN -> {
                    tokenCalls++
                    HttpReply(200, """{"access_token":"new","refresh_token":"r2","expires_in":3600}""")
                }
                KickOAuth.CHANNELS -> {
                    channelCalls++
                    if (r.header("Authorization") == "Bearer old") {
                        HttpReply(401, "")
                    } else {
                        assertEquals("Bearer new", r.header("Authorization"))
                        HttpReply(
                            200,
                            """{"data":[{"broadcaster_user_id":676,"slug":"me","stream":{"url":"rtmps://x/app/","key":"k"}}]}""",
                        )
                    }
                }
                else -> null
            }
        }
        val session = KickSession(this, { stored }, { stored = it }, http, now = { 1_000L })

        assertEquals(KickStreamTarget("rtmps://x/app/", "k"), session.streamTarget())

        assertEquals(1, tokenCalls)
        assertEquals(2, channelCalls)
        assertEquals("r2", stored.refreshToken)
    }

    @Test
    fun `400 и 401 при refresh разлогинивают`() = runTest {
        for (code in listOf(400, 401)) {
            var stored = loggedIn().copy(expiresAtMs = 0)
            val http = TwitchHttp { r ->
                if (r.url.toString() == KickOAuth.TOKEN) HttpReply(code, """{"error":"invalid_grant"}""") else null
            }
            val session = KickSession(this, { stored }, { stored = it }, http, now = { 1_000L })

            assertNull(session.streamTarget())

            assertFalse(stored.loggedIn)
            assertEquals("", stored.refreshToken)
            assertEquals("cid", stored.clientId)
            assertEquals("sec", stored.clientSecret)
        }
    }

    @Test
    fun `сеть и 5xx при refresh не разлогинивают`() = runTest {
        for (reply in listOf<HttpReply?>(null, HttpReply(503, ""))) {
            var stored = loggedIn().copy(expiresAtMs = 0)
            val http = TwitchHttp { r ->
                if (r.url.toString() == KickOAuth.TOKEN) reply else null
            }
            val session = KickSession(this, { stored }, { stored = it }, http, now = { 1_000L })

            assertNull(session.streamTarget())

            assertTrue(stored.loggedIn)
            assertEquals("r1", stored.refreshToken)
        }
    }

    @Test
    fun `канал без адреса или ключа не даёт цель трансляции`() = runTest {
        val bodies = listOf(
            """{"data":[{"broadcaster_user_id":676,"slug":"me","stream":{"url":"","key":"k"}}]}""",
            """{"data":[{"broadcaster_user_id":676,"slug":"me","stream":{"url":"rtmps://x/app/","key":""}}]}""",
        )
        for (body in bodies) {
            var stored = loggedIn()
            val http = TwitchHttp { r ->
                if (r.url.toString() == KickOAuth.CHANNELS) HttpReply(200, body) else null
            }
            val session = KickSession(this, { stored }, { stored = it }, http, now = { 1_000L })

            assertNull(session.streamTarget())
        }
    }

    @Test
    fun `logout чистит токены и отзывает access token`() = runTest {
        var stored = loggedIn()
        var revokeBody = ""
        val http = TwitchHttp { r ->
            when (r.url.toString()) {
                KickOAuth.REVOKE -> {
                    revokeBody = Buffer().also { r.body!!.writeTo(it) }.readUtf8()
                    HttpReply(200, "")
                }
                else -> null
            }
        }
        val session = KickSession(this, { stored }, { stored = it }, http, now = { 1_000L })

        session.logout()
        advanceUntilIdle()

        assertFalse(stored.loggedIn)
        assertEquals("", stored.accessToken)
        assertEquals("", stored.refreshToken)
        assertEquals("cid", stored.clientId)
        assertTrue(revokeBody.contains("token=old"))
    }

    @Test
    fun `два параллельных запроса делают один refresh`() = runTest {
        var stored = loggedIn().copy(expiresAtMs = 0)
        var tokenCalls = 0
        val http = TwitchHttp { r ->
            when (r.url.toString()) {
                KickOAuth.TOKEN -> {
                    tokenCalls++
                    delay(100)
                    HttpReply(200, """{"access_token":"new","refresh_token":"r2","expires_in":3600}""")
                }
                KickOAuth.CHANNELS -> HttpReply(
                    200,
                    """{"data":[{"broadcaster_user_id":676,"slug":"me","stream":{"url":"rtmps://x/app/","key":"k"}}]}""",
                )
                else -> null
            }
        }
        val session = KickSession(
            this,
            { stored },
            { stored = it },
            http,
            now = { testScheduler.currentTime },
        )

        val first = async { session.streamTarget() }
        val second = async { session.streamTarget() }
        advanceUntilIdle()

        assertEquals(1, tokenCalls)
        assertEquals(KickStreamTarget("rtmps://x/app/", "k"), first.await())
        assertEquals(KickStreamTarget("rtmps://x/app/", "k"), second.await())
    }

    @Test
    fun `cancelLogin гасит ожидание и не обменивает код`() = runTest {
        val callback = CompletableDeferred<OAuthCallback?>()
        var stored = cfg
        var httpCalls = 0
        val session = KickSession(
            this,
            { stored },
            { stored = it },
            http = {
                httpCalls++
                null
            },
            now = { 0L },
            receive = { callback.await() },
        )

        session.startLogin("ok")
        advanceUntilIdle()
        assertTrue(session.login.value is KickLoginState.WaitingForBrowser)

        // `receive` здесь — фейк; отмену корутины в реальном LoopbackReceiver
        // делает runInterruptible. Тест фиксирует контракт KickSession:
        // отмена не должна превращаться в Error("timeout").
        session.cancelLogin()
        callback.complete(OAuthCallback("code", "state", null))
        advanceUntilIdle()

        assertEquals(KickLoginState.Idle, session.login.value)
        assertEquals(0, httpCalls)
        assertFalse(stored.loggedIn)
    }
}

package app.brix.streaming.twitch

import app.brix.core.TwitchIntegration
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TwitchSessionTest {

    private fun body(r: Request): String = Buffer().also { r.body?.writeTo(it) }.readUtf8()

    private val loggedIn = TwitchIntegration(
        accessToken = "old",
        refreshToken = "r1",
        expiresAtMs = 0,
        userId = "42",
        login = "me",
    )

    @Test
    fun `истёкший токен обновляется до запроса, новая пара сохраняется сразу`() = runTest {
        var stored = loggedIn
        val saved = mutableListOf<TwitchIntegration>()
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/token") -> {
                    assertTrue(body(r).contains("refresh_token=r1"))
                    HttpReply(200, """{"access_token":"new","refresh_token":"r2","expires_in":14400}""")
                }
                r.url.encodedPath.endsWith("/streams") -> {
                    assertEquals("Bearer new", r.header("Authorization"))
                    HttpReply(200, """{"data":[{"viewer_count":7}]}""")
                }
                else -> null
            }
        }
        val api = TwitchApi("cid", http)
        val session = TwitchSession(this, { stored }, { stored = it; saved += it }, api, now = { 1_000L })
        val result = session.withToken { t, id -> api.viewerCount(t, id) }
        assertEquals(ApiResult.Ok(7), result)
        assertEquals("r2", stored.refreshToken)
        assertEquals(1, saved.size)
    }

    @Test
    fun `после упреждающего refresh отклонённый токен не делает второй запрос`() = runTest {
        var stored = loggedIn.copy(expiresAtMs = 0)
        var tokenCalls = 0
        var streamCalls = 0
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/token") -> {
                    tokenCalls++
                    HttpReply(200, """{"access_token":"new","refresh_token":"r2","expires_in":14400}""")
                }
                r.url.encodedPath.endsWith("/streams") -> {
                    streamCalls++
                    HttpReply(401, """{"message":"Invalid access token"}""")
                }
                else -> null
            }
        }
        val api = TwitchApi("cid", http)
        val session = TwitchSession(this, { stored }, { stored = it }, api, now = { 1_000L })

        val result = session.withToken { t, id -> api.viewerCount(t, id) }

        assertTrue(result is ApiResult.Unauthorized)
        assertEquals(1, tokenCalls)
        assertEquals(1, streamCalls)
    }

    private val baseScopes = listOf(
        TwitchIntegration.SCOPE_BROADCAST,
        TwitchIntegration.SCOPE_REDEMPTIONS,
        TwitchIntegration.SCOPE_BITS,
    )

    @Test
    fun `отозванный токен обновления — выход и понятное состояние`() = runTest {
        var stored = loggedIn.copy(wantStreamKey = true)
        val http = TwitchHttp { HttpReply(400, """{"message":"Invalid refresh token"}""") }
        val session = TwitchSession(this, { stored }, { stored = it }, TwitchApi("cid", http), now = { 1_000L })
        assertNull(session.streamKey())
        assertFalse(stored.loggedIn)
        assertTrue(stored.wantStreamKey)
        assertEquals(TwitchLoginState.Expired, session.login.value)
    }

    @Test
    fun `нужен ли повторный вход — по выданным правам`() {
        val t = loggedIn.copy(
            grantedScopes = baseScopes + TwitchIntegration.SCOPE_FOLLOWERS,
            wantFollows = true,
        )
        assertFalse(t.needsRelogin())
        assertTrue(t.copy(wantStreamKey = true).needsRelogin())
    }

    @Test
    fun `права под алерты и название просим сразу`() {
        val scopes = loggedIn.wantedScopes()
        assertTrue(scopes.contains(TwitchIntegration.SCOPE_BROADCAST))
        assertTrue(scopes.contains(TwitchIntegration.SCOPE_REDEMPTIONS))
        assertTrue(scopes.contains(TwitchIntegration.SCOPE_BITS))
    }

    @Test
    fun `без ключа приложения вход недоступен`() {
        assertFalse(TwitchApi("").configured)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `401 refresh не затирает идущий device flow`() = runTest {
        var stored = loggedIn.copy(expiresAtMs = 0)
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/device") -> HttpReply(
                    200,
                    """{"device_code":"d1","user_code":"ABCD","verification_uri":"https://example.test","expires_in":600,"interval":5}""",
                )
                r.url.encodedPath.endsWith("/token") && body(r).contains("refresh_token=") ->
                    HttpReply(401, """{"message":"Invalid refresh token"}""")
                r.url.encodedPath.endsWith("/token") -> HttpReply(400, """{"message":"authorization_pending"}""")
                else -> null
            }
        }
        val api = TwitchApi("cid", http)
        val session = TwitchSession(this, { stored }, { stored = it }, api, now = { 1_000L })
        session.startLogin()
        runCurrent()
        assertTrue(session.login.value is TwitchLoginState.WaitingForUser)

        val result = session.withToken { _, _ -> ApiResult.Failed }

        assertTrue(result is ApiResult.Unauthorized)
        assertTrue(session.login.value is TwitchLoginState.WaitingForUser)
        session.cancelLogin()
        runCurrent()
    }

    @Test
    fun `сетевой отказ и 5xx при refresh не разлогинивают`() = runTest {
        for (reply in listOf<HttpReply?>(null, HttpReply(503, ""))) {
            var stored = loggedIn.copy(expiresAtMs = 0)
            val session = TwitchSession(
                this,
                { stored },
                { stored = it },
                TwitchApi("cid", TwitchHttp { reply }),
                now = { 1_000L },
            )

            val result = session.withToken { _, _ -> ApiResult.Failed }

            assertTrue(result is ApiResult.Unauthorized)
            assertTrue(stored.loggedIn)
            assertEquals("r1", stored.refreshToken)
            assertEquals(TwitchLoginState.Idle, session.login.value)
        }
    }

    @Test
    fun `401 при refresh разлогинивает и ставит Expired`() = runTest {
        var stored = loggedIn.copy(wantStreamKey = true)
        val http = TwitchHttp { HttpReply(401, """{"message":"Invalid refresh token"}""") }
        val session = TwitchSession(this, { stored }, { stored = it }, TwitchApi("cid", http), now = { 1_000L })

        assertNull(session.streamKey())

        assertFalse(stored.loggedIn)
        assertEquals(TwitchLoginState.Expired, session.login.value)
        assertTrue(stored.wantStreamKey)
    }

    @Test
    fun `битый JSON при refresh не разлогинивает`() = runTest {
        var stored = loggedIn.copy(expiresAtMs = 0)
        val session = TwitchSession(
            this,
            { stored },
            { stored = it },
            TwitchApi("cid", TwitchHttp { HttpReply(200, "not json") }),
            now = { 1_000L },
        )

        val result = session.withToken { _, _ -> ApiResult.Ok(1) }

        assertTrue(result is ApiResult.Unauthorized)
        assertTrue(stored.loggedIn)
        assertEquals("r1", stored.refreshToken)
        assertEquals(TwitchLoginState.Idle, session.login.value)
    }

    @Test
    fun `validateNow обновляет login и права, без входа не ходит в сеть`() = runTest {
        var stored = loggedIn.copy(login = "old", grantedScopes = listOf("bits:read"), expiresAtMs = 10_000_000L)
        val writes = mutableListOf<TwitchIntegration>()
        var calls = 0
        val http = TwitchHttp { _ ->
            calls++
            HttpReply(200, """{"login":"fresh","user_id":"42","scopes":["bits:read","channel:read:redemptions"]}""")
        }
        val session = TwitchSession(
            this,
            { stored },
            { stored = it; writes += it },
            TwitchApi("cid", http),
            now = { 1_000L },
        )

        session.validateNow()

        assertEquals("fresh", stored.login)
        assertEquals(listOf("bits:read", "channel:read:redemptions"), stored.grantedScopes)
        assertEquals("old", stored.accessToken)
        assertEquals(1, writes.size)
        assertEquals(1, calls)

        stored = TwitchIntegration()
        session.validateNow()
        assertEquals("без входа validateNow молчит", 1, calls)
    }

    @Test
    fun `startBackground опрашивает зрителей только при входе`() = runTest {
        val scope = TestScope(testScheduler)
        var stored = loggedIn.copy(expiresAtMs = 10_000_000L)
        var viewerCalls = 0
        val http = TwitchHttp { r ->
            if (r.url.encodedPath.endsWith("/streams")) {
                viewerCalls++
                HttpReply(200, """{"data":[{"viewer_count":7}]}""")
            } else {
                null
            }
        }
        val session = TwitchSession(
            scope,
            { stored },
            { stored = it },
            TwitchApi("cid", http),
            now = { 1_000L },
        )

        session.startBackground { true }
        scope.runCurrent()
        assertEquals(7, session.viewers.value)
        assertEquals(1, viewerCalls)

        stored = TwitchIntegration()
        scope.advanceTimeBy(60_000)
        scope.runCurrent()
        assertNull(session.viewers.value)
        scope.cancel()
    }

    @Test
    fun `startBackground раз в час проверяет вход`() = runTest {
        val scope = TestScope(testScheduler)
        var stored = loggedIn.copy(expiresAtMs = 10_000_000L)
        var validateCalls = 0
        val http = TwitchHttp { r ->
            when {
                r.url.encodedPath.endsWith("/validate") -> {
                    validateCalls++
                    HttpReply(200, """{"login":"me","user_id":"42","scopes":[]}""")
                }
                r.url.encodedPath.endsWith("/streams") -> HttpReply(200, """{"data":[]}""")
                else -> null
            }
        }
        val session = TwitchSession(
            scope,
            { stored },
            { stored = it },
            TwitchApi("cid", http),
            now = { testScheduler.currentTime },
        )

        session.startBackground { false }
        scope.runCurrent()
        assertEquals(0, validateCalls)

        scope.advanceTimeBy(3_600_000)
        scope.runCurrent()
        assertEquals(1, validateCalls)
        scope.cancel()
    }

    @Test
    fun `streamKey разбирает ключ трансляции`() = runTest {
        var stored = loggedIn.copy(expiresAtMs = 10_000_000L)
        val http = TwitchHttp { r ->
            assertEquals("/helix/streams/key", r.url.encodedPath)
            assertEquals("42", r.url.queryParameter("broadcaster_id"))
            HttpReply(200, """{"data":[{"stream_key":"live_123"}]}""")
        }
        val session = TwitchSession(this, { stored }, { stored = it }, TwitchApi("cid", http), now = { 1_000L })

        assertEquals("live_123", session.streamKey())
    }

    @Test
    fun `logout чистит токены и отзывает access token`() = runTest {
        var stored = loggedIn.copy(wantStreamKey = true)
        var revokeBody = ""
        val http = TwitchHttp { r ->
            if (r.url.encodedPath.endsWith("/revoke")) {
                revokeBody = body(r)
                HttpReply(200, "")
            } else {
                null
            }
        }
        val session = TwitchSession(this, { stored }, { stored = it }, TwitchApi("cid", http), now = { 1_000L })

        session.logout()
        runCurrent()

        assertFalse(stored.loggedIn)
        assertEquals("", stored.accessToken)
        assertEquals("", stored.refreshToken)
        assertTrue(stored.wantStreamKey)
        assertTrue("revoke: $revokeBody", revokeBody.contains("token=old"))
    }

    @Test
    fun `два параллельных withToken делают один refresh`() = runTest {
        var stored = loggedIn.copy(expiresAtMs = 0)
        var refreshCalls = 0
        val api = TwitchApi(
            "cid",
            TwitchHttp { r ->
                when {
                    r.url.encodedPath.endsWith("/token") -> {
                        refreshCalls++
                        delay(100)
                        HttpReply(200, """{"access_token":"new","refresh_token":"r2","expires_in":14400}""")
                    }
                    r.url.encodedPath.endsWith("/streams") ->
                        HttpReply(200, """{"data":[{"viewer_count":7}]}""")
                    else -> null
                }
            },
        )
        val session = TwitchSession(
            this,
            { stored },
            { stored = it },
            api,
            now = { testScheduler.currentTime },
        )

        val first = async { session.withToken { token, id -> api.viewerCount(token, id) } }
        val second = async { session.withToken { token, id -> api.viewerCount(token, id) } }
        advanceUntilIdle()

        assertEquals(1, refreshCalls)
        assertEquals(ApiResult.Ok(7), first.await())
        assertEquals(ApiResult.Ok(7), second.await())
    }
}

package app.brix.core.secrets

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import javax.crypto.KeyGenerator

class TwitchTokenStoreTest {

    private lateinit var dir: File
    private lateinit var vault: SecretVault

    @Before
    fun setUp() {
        dir = File.createTempFile("brix-twitch-tokens", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        vault = SecretVault(File(dir, "secrets.bin"), key)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun `токены читаются после перезапуска и лежат не в JSON`() {
        TwitchTokenStore(vault).write(TwitchTokens(access = "a1", refresh = "r1", expiresAtMs = 100))

        val read = TwitchTokenStore(vault).read()

        assertEquals("a1", read.access)
        assertEquals("r1", read.refresh)
        assertEquals(100L, read.expiresAtMs)
        assertTrue(vault.names().contains(TwitchTokens.KEY))
    }

    @Test
    fun `выход из аккаунта очищает запись`() {
        val store = TwitchTokenStore(vault)
        store.write(TwitchTokens(access = "a1", refresh = "r1"))

        store.write(TwitchTokens())

        assertTrue(vault.names().isEmpty())
        assertTrue(TwitchTokenStore(vault).read().blank)
    }

    @Test
    fun `порченое содержимое читается как «не вошёл»`() {
        vault.put(TwitchTokens.KEY, "{ это не json")

        assertTrue(TwitchTokenStore(vault).read().blank)
    }

    @Test
    fun `без записи токенов нет`() {
        assertNull(vault.get(TwitchTokens.KEY))
        assertTrue(TwitchTokenStore(vault).read().blank)
    }
}

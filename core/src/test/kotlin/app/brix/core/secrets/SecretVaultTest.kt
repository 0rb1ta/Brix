package app.brix.core.secrets

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SecretVaultTest {

    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var key: SecretKey

    @Before
    fun setUp() {
        dir = File.createTempFile("brix-vault", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        file = File(dir, "secrets.bin")
        key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun vault(k: SecretKey = key) = SecretVault(file, k)

    @Test
    fun `значения переживают перезапуск`() {
        vault().put("twitch.tokens", """{"refresh":"r1"}""")

        val reopened = vault()

        assertEquals("""{"refresh":"r1"}""", reopened.get("twitch.tokens"))
        assertEquals(setOf("twitch.tokens"), reopened.names())
    }

    @Test
    fun `повторная запись использует новый IV`() {
        vault().put("a", "1")
        val first = file.readBytes()
        vault().put("a", "1")
        val second = file.readBytes()

        assertEquals(first.size, second.size)
        // MAGIC «BRIX1» (5) + IV (12); одинаковый IV ломает уникальность GCM.
        assertFalse(
            first.copyOfRange(5, 17).contentEquals(second.copyOfRange(5, 17)),
        )
    }

    @Test
    fun `на диске нет открытого текста`() {
        vault().put("twitch.tokens", "SECRET-VALUE")

        assertTrue("файл должен существовать", file.exists())
        assertTrue(
            "секрет не должен лежать открытым текстом",
            !String(file.readBytes(), Charsets.ISO_8859_1).contains("SECRET-VALUE"),
        )
    }

    @Test
    fun `запись перезаписывает и удаляет`() {
        val v = vault()
        v.put("a", "1")
        v.put("a", "2")
        v.put("b", "3")
        assertEquals("2", v.get("a"))
        assertEquals(setOf("a", "b"), v.names())

        v.remove("a")

        assertNull(v.get("a"))
        assertEquals(setOf("b"), v.names())
        assertEquals(setOf("b"), vault().names())
    }

    @Test
    fun `повреждённый файл — пустое хранилище, а не падение`() {
        file.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17))

        assertNull(vault().get("twitch.tokens"))
    }

    @Test
    fun `чужой ключ не читает секреты и не роняет приложение`() {
        vault().put("twitch.tokens", "r1")
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        assertNull(vault(otherKey).get("twitch.tokens"))
    }

    @Test
    fun `ошибка записи возвращает false и не роняет`() {
        val blocker = File(dir, "not-a-directory").apply { writeText("x") }
        val broken = SecretVault(File(blocker, "secrets.bin"), key)

        assertFalse(broken.put("a", "1"))
    }
}

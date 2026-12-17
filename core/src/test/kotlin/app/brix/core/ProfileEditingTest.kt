package app.brix.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileEditingTest {

    @Test
    fun `video fields must all be positive integers`() {
        assertTrue(videoFieldsValid("1280", "720", "30", "2500"))
        assertTrue(videoFieldsValid(" 1920 ", "1080", "60", "6000"))
        assertFalse("стёртая ширина", videoFieldsValid("", "720", "30", "2500"))
        assertFalse(videoFieldsValid("1280", "0", "30", "2500"))
        assertFalse(videoFieldsValid("1280", "720", "30k", "2500"))
        assertFalse(videoFieldsValid("1280", "720", "30", "-1"))
    }

    /** Аудит 23.09: правка Wi-Fi на старом профиле с пустым списком давала
     *  два Wi-Fi, и стример читал первый — старое умолчание. */
    @Test
    fun `editing a channel on an empty legacy list does not duplicate it`() {
        val result = emptyList<ConnectionPriority>().withPriority("WIFI", enabled = true, weight = 3)

        assertEquals(1, result.count { it.name.equals("WIFI", ignoreCase = true) })
        assertEquals(3, result.first { it.name == "WIFI" }.weight)
        assertTrue(result.any { it.name == "CELLULAR" })
        assertTrue(result.any { it.name == "ETHERNET" })
    }

    @Test
    fun `editing replaces the entry case-insensitively`() {
        val list = listOf(ConnectionPriority("wifi", weight = 8), ConnectionPriority("CELLULAR", weight = 2))
        val result = list.withPriority("WIFI", enabled = false, weight = 5)

        assertEquals(1, result.count { it.name.equals("WIFI", ignoreCase = true) })
        val wifi = result.first { it.name.equals("WIFI", ignoreCase = true) }
        assertEquals(5, wifi.weight)
        assertFalse(wifi.enabled)
    }

    // --- И2 (аудит 09.11): новый сервер из редактора не делает второй активный ---

    private fun server(id: String, enabled: Boolean = false) = ServerProfile(
        id = id,
        name = id,
        type = ServerType.SRTLA,
        baseUrl = "srtla://$id:5000",
        enabled = enabled,
    )

    @Test
    fun `включённый сервер из редактора выключает остальные`() {
        val result = upsertServerProfile(
            current = listOf(server("a", enabled = true), server("b")),
            profile = server("c", enabled = true),
        )

        assertEquals(listOf("c"), result.filter { it.enabled }.map { it.id })
        assertEquals("порядок не должен меняться", listOf("a", "b", "c"), result.map { it.id })
    }

    @Test
    fun `выключенный сервер не трогает активный`() {
        val result = upsertServerProfile(
            current = listOf(server("a", enabled = true), server("b", enabled = true)),
            profile = server("b", enabled = false),
        )

        assertEquals(listOf("a"), result.filter { it.enabled }.map { it.id })
        assertEquals(listOf("a", "b"), result.map { it.id })
    }

    @Test
    fun `правка активного сервера не переставляет его в конец`() {
        val result = upsertServerProfile(
            current = listOf(server("a", enabled = true), server("b")),
            profile = server("a", enabled = true),
        )

        assertEquals(listOf("a", "b"), result.map { it.id })
        assertEquals(listOf("a"), result.filter { it.enabled }.map { it.id })
    }

    @Test
    fun `удаление активного сервера делает активным следующий`() {
        val result = removeServerProfile(
            listOf(server("a", enabled = true), server("b"), server("c")),
            id = "a",
        )

        assertEquals(listOf("b", "c"), result.map { it.id })
        assertEquals(listOf("b"), result.filter { it.enabled }.map { it.id })
    }

    @Test
    fun `удаление неактивного сервера не меняет активный`() {
        val result = removeServerProfile(
            listOf(server("a", enabled = true), server("b")),
            id = "b",
        )

        assertEquals(listOf("a"), result.map { it.id })
        assertEquals(listOf("a"), result.filter { it.enabled }.map { it.id })
    }

    @Test
    fun `удаление последнего сервера даёт пустой список`() {
        assertTrue(removeServerProfile(listOf(server("a", enabled = true)), id = "a").isEmpty())
    }

    @Test
    fun `новый сервер включается только без активного`() {
        assertFalse(newServerEnabled(listOf(server("a", enabled = true))))
        assertTrue(newServerEnabled(listOf(server("a"))))
        assertTrue(newServerEnabled(emptyList()))
    }
}

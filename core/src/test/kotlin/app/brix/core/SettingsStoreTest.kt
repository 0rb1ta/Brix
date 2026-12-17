package app.brix.core

import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * `SettingsStore` держит ВСЮ конфигурацию пользователя, и цена его ошибки —
 * профили, серверы, оверлеи и раскладка кнопок разом. При этом тестов у него не
 * было ни одного: и резервная копия, и восстановление после порчи держались на
 * комментариях в коде.
 *
 * Проверяется здесь не сериализация (она закрыта в [SettingsSerializationTest]),
 * а поведение на диске — то, ради чего эта запись вообще устроена сложнее, чем
 * `writeText`.
 */
class SettingsStoreTest {

    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = File.createTempFile("brix-settings", "").let { probe ->
            probe.delete()
            probe.mkdirs()
            probe
        }
        file = File(dir, "settings.json")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun store() = SettingsStore(file)

    private fun settingsNamed(name: String) = AppSettings(
        serverProfiles = listOf(
            ServerProfile(id = "s1", name = name, type = ServerType.SRTLA, baseUrl = "srtla://h:5000"),
        ),
    )

    @Test
    fun `отсутствующий файл — это не ошибка, а пустые настройки`() {
        val result = store().load()
        assertTrue(result.isSuccess)
        val loaded = result.getOrNull()!!
        // Всё по умолчанию, КРОМЕ пароля Moblink: он генерируется при первой
        // установке (14.09). Раньше здесь сверялось с `AppSettings()` целиком, и
        // тест честно упал, когда поведение поменяли. И кроме признака мастера:
        // свежая установка его ещё не прошла (16.09).
        assertEquals(AppSettings(moblink = loaded.moblink, onboardingDone = false), loaded)
        assertNotEquals("пароль не остался общеизвестным", "1234", loaded.moblink.password)
        assertEquals(8, loaded.moblink.password.length)
    }

    @Test
    fun `сохранённое читается обратно`() {
        val original = settingsNamed("мой сервер")
        store().save(original)

        val loaded = store().load()
        assertTrue(loaded.isSuccess)
        assertEquals(original.serverProfiles, loaded.getOrNull()?.serverProfiles)
    }

    @Test
    fun `запись не оставляет за собой временный файл`() {
        store().save(settingsNamed("a"))
        assertFalse(File(dir, "settings.json.tmp").exists())
    }

    @Test
    fun `резервная копия хранит ПРЕДЫДУЩЕЕ состояние, а не новое`() {
        val store = store()
        store.save(settingsNamed("первый"))
        store.save(settingsNamed("второй"))

        // Копия делается ДО подмены файла, иначе она бесполезна: обе версии
        // оказались бы одинаковыми, и откатываться было бы не к чему.
        val bak = File(dir, "settings.json.bak")
        assertTrue(bak.exists())
        assertTrue("в копии должно лежать предыдущее", bak.readText().contains("первый"))
        assertTrue(file.readText().contains("второй"))
    }

    @Test
    fun `испорченный файл восстанавливается из резервной копии`() {
        val store = store()
        store.save(settingsNamed("живой"))
        store.save(settingsNamed("новее"))
        // Обрыв записи, севшая флешка, что угодно.
        file.writeText("{ это не json")

        val loaded = store.load()

        assertTrue("порченый основной файл не должен ронять загрузку", loaded.isSuccess)
        assertEquals("живой", loaded.getOrNull()?.serverProfiles?.first()?.name)
    }

    @Test
    fun `когда испорчены оба файла, загрузка честно возвращает ошибку`() {
        val store = store()
        store.save(settingsNamed("a"))
        store.save(settingsNamed("b"))
        file.writeText("{ мусор")
        File(dir, "settings.json.bak").writeText("тоже мусор")

        val loaded = store.load()

        // Молча подставить дефолты здесь нельзя: вызывающий обязан узнать, что
        // конфигурация потеряна, и сказать об этом человеку.
        assertTrue(loaded.isFailure)
    }

    @Test
    fun `испорченный файл без резервной копии — тоже ошибка, а не тишина`() {
        file.writeText("{ мусор")
        assertTrue(store().load().isFailure)
    }

    @Test
    fun `при загрузке применяется миграция старого поля url`() {
        // Схема сменила url на baseUrl; старые файлы на устройствах остались.
        file.writeText(
            """
            {
              "serverProfiles": [
                { "id": "s1", "name": "старый", "type": "SRTLA", "url": "srtla://old:5000" }
              ]
            }
            """.trimIndent(),
        )

        val server = store().load().getOrNull()?.serverProfiles?.first()

        assertEquals("srtla://old:5000", server?.baseUrl)
        assertNull("после миграции старое поле должно опустеть", server?.url)
    }

    // --- Н5 (аудит 09.11): нечитаемый файл не теряется молча ---

    private fun brokenCopies(): List<File> =
        dir.listFiles()?.filter { it.name.startsWith("settings.json.broken-") }.orEmpty()

    @Test
    fun `нечитаемый файл откладывается в сторону, а не затирается`() {
        val store = store()
        store.save(settingsNamed("живой"))
        store.save(settingsNamed("новее"))
        file.writeText("{ это не json")

        val loaded = store.load()

        assertEquals("живой", loaded.getOrNull()?.serverProfiles?.first()?.name)
        assertEquals(SettingsLoadNotice.RESTORED_FROM_BACKUP, store.lastLoadNotice)
        val copy = brokenCopies().single()
        assertEquals("копия обязана сохранить исходное содержимое", "{ это не json", copy.readText())
        // Восстановленное сразу материализуется обратно: иначе предупреждение
        // показывалось бы на каждом холодном старте, пока человек что-нибудь не
        // поменяет.
        assertTrue("основной файл должен снова читаться", file.exists())
        assertFalse("порча не должна вернуться в основной файл", file.readText().contains("это не json"))
        assertEquals("живой", store().load().getOrNull()?.serverProfiles?.first()?.name)
    }

    @Test
    fun `раннее чтение языка не съедает уведомление о восстановлении`() {
        store().save(AppSettings(appearance = AppearanceSettings(language = "ru")))
        store().save(AppSettings(appearance = AppearanceSettings(language = "en")))
        file.writeText("{ это не json")

        val early = store()
        assertEquals("ru", early.peek()?.appearance?.language)
        assertNull("peek не должен выставлять уведомление", early.lastLoadNotice)
        assertTrue("peek не должен переносить битый файл", brokenCopies().isEmpty())
        assertEquals("peek не должен подменять основной файл", "{ это не json", file.readText())

        assertTrue(early.load().isSuccess)
        assertEquals(SettingsLoadNotice.RESTORED_FROM_BACKUP, early.lastLoadNotice)
    }

    @Test
    fun `peek на отсутствующем файле ничего не создаёт`() {
        val store = store()
        assertNull(store.peek())
        assertNull(store.lastLoadNotice)
        assertFalse(file.exists())
        assertFalse(File(dir, "settings.json.bak").exists())
        assertTrue(brokenCopies().isEmpty())
    }

    @Test
    fun `peek при двух битых файлах не трогает их`() {
        file.writeText("{ мусор")
        File(dir, "settings.json.bak").writeText("тоже мусор")
        val store = store()

        assertNull(store.peek())
        assertNull(store.lastLoadNotice)
        assertTrue("peek не должен переносить битый файл", brokenCopies().isEmpty())
        assertEquals("{ мусор", file.readText())
        assertEquals("тоже мусор", File(dir, "settings.json.bak").readText())
    }

    @Test
    fun `после восстановления из копии сохранение не портит резервную копию`() {
        val store = store()
        store.save(settingsNamed("живой"))
        store.save(settingsNamed("новее"))
        file.writeText("{ это не json")
        store.load()

        // Человек поменял настройку — идёт обычное сохранение. Если бы битый
        // файл остался на месте, save() скопировал бы его поверх .bak.
        store.save(settingsNamed("после ремонта"))

        val bak = File(dir, "settings.json.bak").readText()
        assertFalse("резервная копия не должна стать мусором", bak.contains("это не json"))
    }

    @Test
    fun `когда испорчены оба файла, копия всё равно сохраняется и есть уведомление`() {
        file.writeText("{ мусор")
        File(dir, "settings.json.bak").writeText("тоже мусор")
        val store = store()

        val loaded = store.load()

        assertTrue(loaded.isFailure)
        assertEquals(SettingsLoadNotice.RESET_TO_DEFAULTS, store.lastLoadNotice)
        assertEquals("{ мусор", brokenCopies().single().readText())
    }

    @Test
    fun `обычная загрузка не оставляет уведомления`() {
        val store = store()
        store.save(settingsNamed("живой"))

        assertTrue(store.load().isSuccess)
        assertNull(store.lastLoadNotice)
        assertTrue(brokenCopies().isEmpty())
    }

    @Test
    fun `незнакомое значение enum не убивает все настройки`() {
        // Настройки от более новой версии приложения: откат версии не должен
        // выглядеть как «всё пропало» (аудит 09.11, Н5).
        store().save(AppSettings(streamProfiles = listOf(StreamProfile(id = "p1", name = "живой"))))
        val text = file.readText()
        assertTrue("фикстура должна содержать значение enum, иначе тест пустой", text.contains("\"BELABOX\""))
        file.writeText(text.replace("\"BELABOX\"", "\"FUTURE_ALGORITHM\""))

        val loaded = store().load()

        assertTrue("файл с незнакомым значением должен читаться", loaded.isSuccess)
        assertEquals(
            "незнакомое значение заменяется умолчанием поля",
            AbrAlgorithm.BELABOX,
            loaded.getOrNull()?.streamProfiles?.first()?.adaptiveBitrate?.algorithm,
        )
    }

    @Test
    fun `незнакомый или отсутствующий тип сервера не роняет файл`() {
        file.writeText(
            """
            {
              "serverProfiles": [
                { "id": "s1", "name": "будущий", "type": "FUTURE_TRANSPORT", "baseUrl": "srtla://h:5000" },
                { "id": "s2", "name": "без типа", "baseUrl": "rtmp://h/app" }
              ]
            }
            """.trimIndent(),
        )

        val loaded = store().load()

        assertTrue("файл с незнакомым типом должен читаться", loaded.isSuccess)
        val servers = loaded.getOrNull()?.serverProfiles.orEmpty()
        assertEquals(listOf("будущий", "без типа"), servers.map { it.name })
        assertEquals(ServerType.SRTLA, servers[0].type)
        assertEquals(ServerType.SRTLA, servers[1].type)
    }

    @Test
    fun `неудачная запись возвращает false`() {
        val store = store()
        assertTrue(store.save(settingsNamed("a")))

        dir.setWritable(false)
        try {
            val writable = runCatching { File(dir, "probe").createNewFile() }.getOrDefault(false)
            assumeTrue("каталог всё ещё доступен на запись, тест неприменим", !writable)
            assertFalse("провал записи должен быть виден вызывающему", store.save(settingsNamed("b")))
        } finally {
            dir.setWritable(true)
        }
    }
}

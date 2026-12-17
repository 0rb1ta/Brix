package app.brix.core

import android.content.Context
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

object Ids {
    fun newId(): String = UUID.randomUUID().toString()
}

/** Итог загрузки настроек, о котором надо сказать человеку. */
enum class SettingsLoadNotice {
    /** Основной файл нечитаем, настройки взяты из резервной копии. */
    RESTORED_FROM_BACKUP,

    /** Нечитаемы и файл, и копия: работаем на умолчаниях. */
    RESET_TO_DEFAULTS,
}

class SettingsStore(
    private val file: File,
    private val json: Json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
        // Незнакомое значение enum (настройки от более новой версии) — не повод
        // объявить весь файл битым: берём умолчание поля, если оно задано.
        // Поля без умолчания (например ServerProfile.type) всё ещё роняют разбор.
        coerceInputValues = true
    },
) {
    /** Чем закончилась последняя загрузка; `null` — всё прочиталось как обычно. */
    @Volatile
    var lastLoadNotice: SettingsLoadNotice? = null
        private set

    /** Имя копии нечитаемого файла, если её удалось сохранить. */
    @Volatile
    var lastBrokenCopyName: String? = null
        private set

    /** Удалась ли последняя запись. После `load()` показывает, записалось ли
     *  восстановление из `.bak`. */
    @Volatile
    var lastSaveFailed: Boolean = false
        private set

    /**
     * Load settings from disk. Нечитаемый основной файл убирается в копию,
     * затем пробуется `.bak`; если нечитаемы оба — возвращается failure, а
     * вызывающий работает на умолчаниях ([lastLoadNotice] =
     * [SettingsLoadNotice.RESET_TO_DEFAULTS]).
     */
    @Synchronized
    fun load(): Result<AppSettings> {
        lastLoadNotice = null
        lastBrokenCopyName = null
        // Primary missing or corrupt → try the backup before giving up.
        val bak = File(file.parent, "${file.name}.bak")
        val primary = readSettings(file)
        if (primary != null && primary.isSuccess) return primary
        // Убираем нечитаемый файл с пути сохранения, иначе его затрёт первая же
        // запись, а копия в .bak станет мусором.
        val primaryUnreadable = file.exists()
        if (primaryUnreadable) {
            lastBrokenCopyName = moveUnreadableAside()
            android.util.Log.w(
                "SettingsStore",
                "settings.json unreadable, copy kept as ${lastBrokenCopyName ?: "<failed>"}",
            )
        }
        val fromBak = readSettings(bak)
        if (fromBak != null && fromBak.isSuccess) {
            lastLoadNotice = SettingsLoadNotice.RESTORED_FROM_BACKUP
            android.util.Log.w("SettingsStore", "settings.json unreadable, restored from .bak")
            // Материализуем восстановленное обратно в основной файл. Иначе до
            // первого изменения настроек каждый холодный старт снова читает
            // .bak и снова показывает человеку предупреждение.
            runCatching { save(fromBak.getOrThrow()) }
            return fromBak
        }
        if (primaryUnreadable) lastLoadNotice = SettingsLoadNotice.RESET_TO_DEFAULTS
        // Файла нет вовсе — это первая установка. Пароль Moblink генерируем здесь,
        // а не оставляем значением по умолчанию: служба поднимается в локальной
        // сети, и одинаковый пароль у всех владельцев приложения — не пароль.
        return primary ?: Result.success(
            AppSettings(
                moblink = MoblinkSettings(password = generateMoblinkPassword()),
                onboardingDone = false,
            ),
        )
    }

    /**
     * Чтение без побочных эффектов для раннего старта: язык нужен в
     * `attachBaseContext`, но полный [load] там переносит битый файл,
     * восстанавливает `.bak` и выставляет [lastLoadNotice], после чего ViewModel
     * уже не покажет человеку предупреждение. Ничего не двигает и не пишет.
     */
    fun peek(): AppSettings? {
        val bak = File(file.parent, "${file.name}.bak")
        return readSettings(file)?.getOrNull() ?: readSettings(bak)?.getOrNull()
    }

    /** Читает файл, если он есть; отсутствие файла и ошибка разбора — null. */
    private fun readSettings(target: File): Result<AppSettings>? =
        if (target.exists()) {
            runCatching { json.decodeFromString<AppSettings>(target.readText()).migrate() }
        } else {
            null
        }

    /** @return имя копии или null, если сохранить её не вышло. */
    private fun moveUnreadableAside(): String? {
        val target = File(file.parent, "${file.name}.broken-${System.currentTimeMillis()}")
        if (runCatching { file.renameTo(target) }.getOrDefault(false)) return target.name
        // rename может не пройти (чужая файловая система, занятый файл) — тогда
        // хотя бы копия, но предупредить надо: оригинал останется и его затрёт
        // ближайшее сохранение.
        return if (runCatching { file.copyTo(target, overwrite = true) }.isSuccess) {
            // Копия есть — оригинал убираем. Оставить его нельзя: первое же
            // сохранение скопирует испорченный файл поверх здорового .bak, то
            // есть ровно тот симптом, ради которого всё это затевалось.
            if (!runCatching { file.delete() }.getOrDefault(false)) {
                android.util.Log.e("SettingsStore", "settings.json copied aside but not removed")
            }
            target.name
        } else {
            null
        }
    }

    /**
     * Atomic save: write tmp → fsync → backup old → rename tmp → settings.
     * If the process dies mid-write only the tmp file is left behind; on next
     * load the old settings.json (or its .bak) is still intact.
     */
    /** @return false, если записать не удалось (обычно нет места) — настройки
     *  остались только в памяти. */
    @Synchronized
    fun save(settings: AppSettings): Boolean {
        file.parentFile?.mkdirs()
        val tmp = File(file.parent, "${file.name}.tmp")
        val bak = File(file.parent, "${file.name}.bak")

        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(json.encodeToString(AppSettings.serializer(), settings).toByteArray())
                fos.fd.sync()
            }
            // Copy (not rename!) the current file to .bak: if the tmp→target
            // rename below failed after a rename-based backup, settings.json
            // would be GONE and the user wiped to defaults despite a healthy
            // backup existing.
            if (file.exists()) file.copyTo(bak, overwrite = true)
            if (!tmp.renameTo(file)) {
                // Rename can legitimately fail (cross-device, target locked):
                // copy is the fallback instead of a non-atomic writeText.
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            lastSaveFailed = false
            return true
        } catch (e: Exception) {
            android.util.Log.e("SettingsStore", "save failed; previous settings kept", e)
            lastSaveFailed = true
            return false
        }
    }

    companion object {
        fun create(context: Context): SettingsStore =
            SettingsStore(File(context.filesDir, "settings.json"))
    }
}

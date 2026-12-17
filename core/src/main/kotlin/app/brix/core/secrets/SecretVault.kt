package app.brix.core.secrets

import android.util.Log
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Зашифрованное хранилище секретов: один файл, много значений под одним ключом.
 * Ключ приходит снаружи готовым — в приложении это ключ из Android Keystore, в
 * тестах обычный AES, поэтому крипта проверяется без телефона.
 *
 * Любая ошибка чтения (файла нет, ключ сменился, блоб побит) — это пустое
 * хранилище и запись в лог, а не падение: человек просто войдёт заново.
 * Запись возвращает false, если файл сохранить не удалось.
 */
class SecretVault(
    private val file: File,
    private val key: SecretKey,
) {
    private var cache: MutableMap<String, String>? = null

    @Synchronized
    fun get(name: String): String? = load()[name]

    @Synchronized
    fun put(name: String, value: String): Boolean {
        val values = load()
        values[name] = value
        return write(values)
    }

    @Synchronized
    fun remove(name: String): Boolean {
        val values = load()
        return if (values.remove(name) != null) write(values) else true
    }

    @Synchronized
    fun names(): Set<String> = load().keys.toSet()

    private fun load(): MutableMap<String, String> {
        cache?.let { return it }
        val values = read()
        cache = values
        return values
    }

    private fun read(): MutableMap<String, String> {
        if (!file.exists()) return mutableMapOf()
        return try {
            val blob = file.readBytes()
            if (blob.size < MAGIC.size + IV_SIZE + TAG_SIZE) return mutableMapOf()
            val magic = blob.copyOfRange(0, MAGIC.size)
            if (!magic.contentEquals(MAGIC)) return mutableMapOf()
            val iv = blob.copyOfRange(MAGIC.size, MAGIC.size + IV_SIZE)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_SIZE * 8, iv))
            val plain = cipher.doFinal(blob, MAGIC.size + IV_SIZE, blob.size - MAGIC.size - IV_SIZE)
            val text = String(plain, StandardCharsets.UTF_8)
            json.decodeFromString(MAP_SERIALIZER, text).toMutableMap()
        } catch (e: Exception) {
            Log.w(TAG, "secret vault unreadable; starting empty", e)
            mutableMapOf()
        }
    }

    private fun write(values: Map<String, String>): Boolean {
        cache = values.toMutableMap()
        val plain = json.encodeToString(MAP_SERIALIZER, values).toByteArray(StandardCharsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // Android Keystore сам генерирует IV для GCM: передавать свой нельзя
            // (InvalidAlgorithmParameterException: Caller-provided IV not permitted).
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            check(iv.size == IV_SIZE) { "unexpected GCM IV size ${iv.size}" }
            val encrypted = cipher.doFinal(plain)
            file.parentFile?.mkdirs()
            val tmp = File(file.parent, "${file.name}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(MAGIC)
                out.write(iv)
                out.write(encrypted)
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            return true
        } catch (e: Exception) {
            // Не даём падению записи утащить за собой вход: значения остаются в
            // памяти до перезапуска, и это лучше, чем упасть посреди эфира.
            Log.e(TAG, "secret vault write failed", e)
            return false
        }
    }

    private companion object {
        const val TAG = "BrixSecrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_SIZE = 16
        val MAGIC = "BRIX1".toByteArray(StandardCharsets.US_ASCII)
        val json = Json { ignoreUnknownKeys = true }
        val MAP_SERIALIZER = MapSerializer(String.serializer(), String.serializer())
    }
}

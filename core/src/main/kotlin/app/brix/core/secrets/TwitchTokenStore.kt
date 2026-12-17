package app.brix.core.secrets

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Токены Twitch одним блобом: одна запись в хранилище вместо трёх полей. */
@Serializable
data class TwitchTokens(
    val access: String = "",
    val refresh: String = "",
    val expiresAtMs: Long = 0,
) {
    val blank: Boolean get() = access.isBlank() && refresh.isBlank()

    companion object {
        const val KEY = "twitch.tokens"
    }
}

/** Токены Twitch в [SecretVault]: чтение терпимо к порче, запись атомарна. */
class TwitchTokenStore(private val vault: SecretVault) {
    fun read(): TwitchTokens {
        val raw = vault.get(TwitchTokens.KEY) ?: return TwitchTokens()
        return runCatching { json.decodeFromString<TwitchTokens>(raw) }.getOrElse { TwitchTokens() }
    }

    fun write(tokens: TwitchTokens): Boolean =
        if (tokens.blank) {
            vault.remove(TwitchTokens.KEY)
        } else {
            vault.put(TwitchTokens.KEY, json.encodeToString(tokens))
        }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

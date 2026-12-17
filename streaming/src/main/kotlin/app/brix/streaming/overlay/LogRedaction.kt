package app.brix.streaming.overlay

/**
 * Хост и порт из адреса — то, что можно писать в лог.
 *
 * Диагностика уезжает чужим людям, а у виджетов и донат-сервисов путь и запрос
 * несут токен (`…/alert/<token>`, `?token=…`) и адреса медиа донатов. Поэтому в
 * лог идёт только хост: по нему видно, какой сервис ответил, а доступа он не даёт
 * (аудит 09.11, О1).
 */
internal fun hostForLog(url: String): String {
    if (url.isBlank()) return "<empty>"
    val schemeEnd = url.indexOf("://")
    val rest = if (schemeEnd >= 0) url.substring(schemeEnd + 3) else url
    val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }
    // userinfo (`user:pass@`) — тоже доступ, его в лог не пускаем.
    return authority.substringAfterLast('@').ifBlank { "<empty>" }
}

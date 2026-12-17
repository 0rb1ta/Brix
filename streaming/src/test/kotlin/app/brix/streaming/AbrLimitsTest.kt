package app.brix.streaming

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Регрессия аудита 09.11 (Т2): минимум ABR выше целевого ронял приложение.
 *
 * `coerceIn(min, max)` с `min > max` бросает `IllegalArgumentException`. Значения
 * приходят не только из редактора профиля: импорт по ссылке и файлы настроек от
 * старых версий редактор не проходят. В RTMP это падение при каждом входе на экран
 * эфира (регулятор конфигурируется всегда, даже с выключенным ABR), в SRTLA —
 * падение посреди эфира в корутине цикла ABR.
 */
class AbrLimitsTest {

    private fun congested() = SrtStats(
        rttMs = 50.0,
        packetsInFlight = 400.0,
        mbpsSendRate = 7.0,
        latencyMs = 1000,
    )

    @Test
    fun `SRT-регулятор не падает, когда минимум выше целевого`() {
        val abr = AdaptiveBitrateSrtBelabox(
            targetBitrate = 6_000_000,
            minimumBitrate = 1_000_000,
            initialBitrate = 2_500_000,
            clock = { 0L },
        )

        // Целевой 800 кбит/с при минимуме по умолчанию 1000 — ровно этот профиль
        // раньше давал исключение на первом же такте регулятора.
        abr.configure(target = 800_000, min = 1_000_000, initial = 800_000)
        abr.update(congested())

        assertEquals(800, abr.currentBitrateKbps())
    }

    @Test
    fun `TCP-регулятор не падает, когда минимум выше целевого`() {
        val regulator = QueueBitrateRegulator(
            targetBitrate = 6_000_000,
            minimumBitrate = 1_000_000,
            clock = { 0L },
        )

        regulator.configure(target = 800_000, min = 1_000_000)

        assertEquals(800_000L, regulator.current())
    }

    @Test
    fun `живое обновление границ тоже не оставляет минимум выше целевого`() {
        val abr = AdaptiveBitrateSrtBelabox(
            targetBitrate = 6_000_000,
            minimumBitrate = 1_000_000,
            initialBitrate = 2_500_000,
            clock = { 0L },
        )

        abr.updateLimits(target = 800_000, min = 1_000_000)
        abr.update(congested())

        assertEquals(800, abr.currentBitrateKbps())
    }
}

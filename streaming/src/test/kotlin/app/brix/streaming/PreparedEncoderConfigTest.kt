package app.brix.streaming

import app.brix.core.AudioProcessing
import app.brix.core.AudioSettings
import app.brix.core.Codec
import app.brix.core.MicSource
import app.brix.core.StreamProfile
import app.brix.core.VideoSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PreparedEncoderConfigTest {

    private val profile = StreamProfile(id = "p", name = "p", video = VideoSettings())
    private val audio = AudioSettings()

    private fun config(
        profile: StreamProfile = this.profile,
        audio: AudioSettings = this.audio,
    ) = PreparedEncoderConfig.of(profile, audio)

    @Test
    fun `те же параметры не требуют пересборки`() {
        assertEquals(config(), config(profile.copy(video = profile.video.copy())))
    }

    @Test
    fun `смена любого видео-параметра требует пересборки`() {
        val base = config()
        listOf(
            profile.video.copy(width = 1920),
            profile.video.copy(height = 1080),
            profile.video.copy(fps = 60),
            profile.video.copy(bitrateKbps = 4000),
            profile.video.copy(codec = Codec.HEVC),
            profile.video.copy(keyframeIntervalSec = 1),
        ).forEach { video ->
            assertNotEquals("видео: $video", base, config(profile.copy(video = video)))
        }
    }

    @Test
    fun `смена запечённых аудио-параметров требует пересборки`() {
        val base = config()
        listOf(
            audio.copy(sampleRate = 44_100),
            audio.copy(stereo = false),
            audio.copy(bitrateKbps = 96),
        ).forEach { changed ->
            assertNotEquals("аудио: $changed", base, config(audio = changed))
        }
    }

    @Test
    fun `живые настройки микрофона не требуют пересборки`() {
        val live = audio.copy(
            micGain = 2f,
            micSource = MicSource.BUILTIN,
            micDeviceName = "mic",
            processing = AudioProcessing.MIC,
        )

        assertEquals(config(), config(audio = live))
    }

    @Test
    fun `без профиля используются умолчания видео`() {
        assertEquals(PreparedEncoderConfig.of(null, audio), PreparedEncoderConfig.of(profile, audio))
    }
}

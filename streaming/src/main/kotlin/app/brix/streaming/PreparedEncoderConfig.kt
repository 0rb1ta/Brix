package app.brix.streaming

import app.brix.core.AudioSettings
import app.brix.core.Codec
import app.brix.core.StreamProfile
import app.brix.core.VideoSettings

/**
 * Параметры, запечённые в энкодер при prepare(). Ранний выход должен
 * пересобирать энкодер при изменении любого из них, а не только кодека и
 * keyframe: иначе 1080p → 720p до перезапуска приложения не доезжает.
 */
internal data class PreparedEncoderConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val videoBitrateKbps: Int,
    val codec: Codec,
    val keyframeIntervalSec: Int,
    val audioSampleRate: Int,
    val audioStereo: Boolean,
    val audioBitrateKbps: Int,
) {
    companion object {
        fun of(profile: StreamProfile?, audio: AudioSettings): PreparedEncoderConfig {
            val video = profile?.video ?: VideoSettings()
            return PreparedEncoderConfig(
                width = video.width,
                height = video.height,
                fps = video.fps,
                videoBitrateKbps = video.bitrateKbps,
                codec = video.codec,
                keyframeIntervalSec = video.keyframeIntervalSec,
                audioSampleRate = audio.sampleRate,
                audioStereo = audio.stereo,
                audioBitrateKbps = audio.bitrateKbps,
            )
        }
    }
}

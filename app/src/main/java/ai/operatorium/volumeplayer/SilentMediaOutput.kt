package ai.operatorium.volumeplayer

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log

/** Keeps music volume keys active with the display off while the content player is paused. */
internal class SilentMediaOutput {
    private var track: AudioTrack? = null

    fun start(): Boolean {
        if (track != null) return true
        var newTrack: AudioTrack? = null
        return try {
            val sampleRate = AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC)
                .takeIf { it > 0 } ?: 48_000
            val frames = sampleRate * 5
            val silence = ByteArray(frames * 2)
            val output = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(silence.size)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
                .build()
            newTrack = output
            // Upload once; the audio server loops the zeros without an application refill timer.
            check(output.write(silence, 0, silence.size) == silence.size)
            check(output.setLoopPoints(0, frames, -1) == AudioTrack.SUCCESS)
            output.play()
            track = output
            true
        } catch (e: RuntimeException) {
            newTrack?.release()
            Log.e("SilentMediaOutput", "Cannot keep screen-off music volume keys active", e)
            false
        }
    }

    fun stop() {
        val output = track ?: return
        track = null
        output.release()
    }
}

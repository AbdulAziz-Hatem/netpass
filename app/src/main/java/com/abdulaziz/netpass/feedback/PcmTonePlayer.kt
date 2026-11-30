package com.abdulaziz.netpass.feedback

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import com.abdulaziz.netpass.camera.RadarLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

/**
 * Synthesizes pure-sine PCM cues in memory and plays them via lazily allocated static [AudioTrack]s
 * serialized on a single-threaded dispatcher.
 */
internal class PcmTonePlayer {

    private enum class Tone {
        RADAR_IDLE,
        RADAR_FAR,
        RADAR_NEAR,
        HOLD_STILL,
        CAPTURE_SHUTTER,
        SUCCESS,
        ERROR
    }

    private val released = AtomicBoolean(false)

    // Serialize all AudioTrack operations onto a single worker to prevent stop/reload/play races.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val audioDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val audioScope = CoroutineScope(audioDispatcher + SupervisorJob())

    private val buffers = arrayOfNulls<ShortArray?>(Tone.entries.size)
    private val tracks = arrayOfNulls<AudioTrack?>(Tone.entries.size)

    fun playSuccessChord() = playTone(Tone.SUCCESS)

    fun playErrorTone() = playTone(Tone.ERROR)

    fun playHoldStillCue() = playTone(Tone.HOLD_STILL)

    fun playCaptureShutter() = playTone(Tone.CAPTURE_SHUTTER)

    fun playRadarTick(level: RadarLevel) {
        when (level) {
            RadarLevel.IDLE -> playTone(Tone.RADAR_IDLE)
            RadarLevel.TRACKING_FAR -> playTone(Tone.RADAR_FAR)
            RadarLevel.TRACKING_NEAR -> playTone(Tone.RADAR_NEAR)
            RadarLevel.LOCKING -> Unit
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        audioScope.launch {
            for (i in tracks.indices) {
                releaseTrackSafely(tracks[i])
                tracks[i] = null
                buffers[i] = null
            }
            audioScope.cancel()
        }
    }

    private fun playTone(tone: Tone) {
        if (released.get()) return
        audioScope.launch {
            if (released.get()) return@launch
            try {
                val index = tone.ordinal
                val buffer = getOrCreateBuffer(tone)
                val existing = tracks[index]
                if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
                    try {
                        if (existing.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            existing.stop()
                        }
                        existing.reloadStaticData()
                        existing.play()
                        return@launch
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "AudioTrack reload failed, recreating static track", e)
                        releaseTrackSafely(existing)
                        tracks[index] = null
                    }
                } else if (existing != null) {
                    releaseTrackSafely(existing)
                    tracks[index] = null
                }

                val freshTrack = createStaticTrack(buffer)
                tracks[index] = freshTrack
                if (freshTrack != null && freshTrack.state == AudioTrack.STATE_INITIALIZED) {
                    freshTrack.play()
                }
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack playback failed", e)
            }
        }
    }

    private fun getOrCreateBuffer(tone: Tone): ShortArray {
        val index = tone.ordinal
        buffers[index]?.let { return it }
        val created = when (tone) {
            Tone.RADAR_IDLE -> generateSineBuffer(620.0, 22, 0.18f)
            Tone.RADAR_FAR -> generateSineBuffer(840.0, 22, 0.24f)
            Tone.RADAR_NEAR -> generateSineBuffer(1080.0, 20, 0.28f)
            Tone.HOLD_STILL -> generateHoldStillBuffer()
            Tone.CAPTURE_SHUTTER -> generateCaptureShutterBuffer()
            Tone.SUCCESS -> generateSuccessChordBuffer()
            Tone.ERROR -> generateErrorBuffer()
        }
        buffers[index] = created
        return created
    }

    private fun sonificationUsage(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
        } else {
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
        }
    }

    private fun createStaticTrack(buffer: ShortArray): AudioTrack? {
        return try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(sonificationUsage())
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(buffer.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                releaseTrackSafely(track)
                return null
            }
            track.write(buffer, 0, buffer.size)
            track
        } catch (e: Exception) {
            Log.w(TAG, "Failed creating static AudioTrack", e)
            null
        }
    }

    private fun releaseTrackSafely(track: AudioTrack?) {
        try {
            track?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Failed releasing AudioTrack", e)
        }
    }

    private fun generateSineBuffer(freqHz: Double, durationMs: Int, volume: Float): ShortArray {
        val numSamples = (SAMPLE_RATE * (durationMs / 1000.0)).toInt().coerceAtLeast(1)
        val buffer = ShortArray(numSamples)
        val fadeIn = minOf(150, numSamples / 3).coerceAtLeast(1)
        val fadeOut = minOf(300, numSamples / 3).coerceAtLeast(1)
        for (i in 0 until numSamples) {
            val angle = 2.0 * Math.PI * i / (SAMPLE_RATE / freqHz)
            val fadeFactor = when {
                i < fadeIn -> i / fadeIn.toDouble()
                i > numSamples - fadeOut -> (numSamples - i) / fadeOut.toDouble()
                else -> 1.0
            }
            buffer[i] = (sin(angle) * 32767 * volume * fadeFactor).toInt().toShort()
        }
        return buffer
    }

    private fun concatenateToneParts(vararg parts: ShortArray): ShortArray {
        val total = parts.sumOf { it.size }
        val result = ShortArray(total)
        var offset = 0
        for (part in parts) {
            System.arraycopy(part, 0, result, offset, part.size)
            offset += part.size
        }
        return result
    }

    private fun generateHoldStillBuffer(): ShortArray {
        val note1 = generateSineBuffer(740.0, 45, 0.42f)
        val gap = ShortArray((SAMPLE_RATE * 0.015).toInt())
        val note2 = generateSineBuffer(1046.5, 75, 0.48f)
        return concatenateToneParts(note1, gap, note2)
    }

    private fun generateCaptureShutterBuffer(): ShortArray {
        val click1 = generateSineBuffer(1200.0, 22, 0.45f)
        val gap = ShortArray((SAMPLE_RATE * 0.015).toInt())
        val click2 = generateSineBuffer(1568.0, 45, 0.50f)
        return concatenateToneParts(click1, gap, click2)
    }

    private fun generateSuccessChordBuffer(): ShortArray {
        val c5 = generateSineBuffer(523.25, 90, 0.6f)
        val e5 = generateSineBuffer(659.25, 90, 0.65f)
        val g5 = generateSineBuffer(783.99, 180, 0.7f)
        val gap = ShortArray((SAMPLE_RATE * 0.05).toInt())
        return concatenateToneParts(c5, gap, e5, gap, g5)
    }

    private fun generateErrorBuffer(): ShortArray {
        val high = generateSineBuffer(280.0, 110, 0.75f)
        val gap = ShortArray((SAMPLE_RATE * 0.04).toInt())
        val low = generateSineBuffer(130.0, 190, 0.8f)
        return concatenateToneParts(high, gap, low)
    }

    companion object {
        private const val TAG = "PcmTonePlayer"
        private const val SAMPLE_RATE = 44100
    }
}

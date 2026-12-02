package com.abdulaziz.netpass.feedback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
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
 * Synthesizes harmonic-rich PCM cues in memory and plays them via static [AudioTrack]s
 * serialized on a single-threaded dispatcher.
 */
internal class PcmTonePlayer(
    context: Context,
    private val isScreenReaderActive: () -> Boolean = { false }
) {

    private enum class Tone {
        RADAR_IDLE,
        RADAR_FAR,
        RADAR_NEAR,
        HOLD_STILL,
        CAPTURE_SHUTTER,
        SUCCESS,
        ERROR
    }

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val released = AtomicBoolean(false)

    // Serialize all AudioTrack operations onto a single worker to prevent stop/play races.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val audioDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val audioScope = CoroutineScope(audioDispatcher + SupervisorJob())

    private val buffers = arrayOfNulls<ShortArray?>(Tone.entries.size)
    private val tracks = arrayOfNulls<AudioTrack?>(Tone.entries.size)
    private val trackUsages = IntArray(Tone.entries.size) { UNSET_USAGE }

    private val minBufferSamples: Int by lazy {
        val rawMinBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val safeBytes = if (rawMinBytes > 0) rawMinBytes else DEFAULT_MIN_BUFFER_BYTES
        (safeBytes + 1) / 2
    }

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
                trackUsages[i] = UNSET_USAGE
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
                val targetUsage = resolveTargetUsage()
                val existing = tracks[index]

                if (existing != null &&
                    existing.state == AudioTrack.STATE_INITIALIZED &&
                    trackUsages[index] == targetUsage
                ) {
                    if (tryReplayStaticTrack(existing)) {
                        return@launch
                    }
                    releaseTrackSafely(existing)
                    tracks[index] = null
                    trackUsages[index] = UNSET_USAGE
                } else if (existing != null) {
                    releaseTrackSafely(existing)
                    tracks[index] = null
                    trackUsages[index] = UNSET_USAGE
                }

                val freshTrack = createStaticTrack(buffer, targetUsage)
                tracks[index] = freshTrack
                trackUsages[index] = if (freshTrack != null) targetUsage else UNSET_USAGE
                if (freshTrack != null && freshTrack.state == AudioTrack.STATE_INITIALIZED) {
                    freshTrack.play()
                }
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack playback failed", e)
            }
        }
    }

    private fun tryReplayStaticTrack(track: AudioTrack): Boolean {
        return try {
            if (track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                track.stop()
            }
            val headStatus = track.setPlaybackHeadPosition(0)
            if (headStatus != AudioTrack.SUCCESS) {
                return false
            }
            track.setVolume(AudioTrack.getMaxVolume())
            track.play()
            true
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack rewind failed, recreating static track", e)
            false
        }
    }

    private fun resolveTargetUsage(): Int {
        val am = audioManager ?: return AudioAttributes.USAGE_MEDIA
        val musicVolume = readStreamVolumeSafely(am, AudioManager.STREAM_MUSIC)
        val maxMusicVolume = readStreamMaxVolumeSafely(am, AudioManager.STREAM_MUSIC)
        val accessibilityVolume = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            readStreamVolumeSafely(am, AudioManager.STREAM_ACCESSIBILITY)
        } else {
            0
        }
        return selectAudioUsage(
            musicVolume = musicVolume,
            maxMusicVolume = maxMusicVolume,
            accessibilityVolume = accessibilityVolume,
            isScreenReaderActive = isScreenReaderActive(),
            sdkInt = Build.VERSION.SDK_INT
        )
    }

    private fun readStreamVolumeSafely(am: AudioManager, streamType: Int): Int {
        return try {
            am.getStreamVolume(streamType)
        } catch (_: Exception) {
            -1
        }
    }

    private fun readStreamMaxVolumeSafely(am: AudioManager, streamType: Int): Int {
        return try {
            am.getStreamMaxVolume(streamType)
        } catch (_: Exception) {
            -1
        }
    }

    private fun getOrCreateBuffer(tone: Tone): ShortArray {
        val index = tone.ordinal
        buffers[index]?.let { return it }
        val core = when (tone) {
            Tone.RADAR_IDLE -> generateHarmonicBuffer(620.0, 24, 0.28f, h2Weight = 0.25, h3Weight = 0.0)
            Tone.RADAR_FAR -> generateHarmonicBuffer(840.0, 24, 0.36f, h2Weight = 0.25, h3Weight = 0.0)
            Tone.RADAR_NEAR -> generateHarmonicBuffer(1120.0, 22, 0.42f, h2Weight = 0.25, h3Weight = 0.0)
            Tone.HOLD_STILL -> generateHoldStillBuffer()
            Tone.CAPTURE_SHUTTER -> generateCaptureShutterBuffer()
            Tone.SUCCESS -> generateSuccessChordBuffer()
            Tone.ERROR -> generateErrorBuffer()
        }
        val padded = padForHalAndMinBuffer(core)
        buffers[index] = padded
        return padded
    }

    private fun padForHalAndMinBuffer(core: ShortArray): ShortArray {
        val preSamples = (SAMPLE_RATE * (PRE_ROLL_MS / 1000.0)).toInt()
        val postSamples = (SAMPLE_RATE * (POST_ROLL_MS / 1000.0)).toInt()
        val totalSamples = maxOf(preSamples + core.size + postSamples, minBufferSamples)
        val padded = ShortArray(totalSamples)
        System.arraycopy(core, 0, padded, preSamples, core.size)
        return padded
    }

    private fun createStaticTrack(buffer: ShortArray, usage: Int): AudioTrack? {
        return try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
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

            var offset = 0
            while (offset < buffer.size) {
                val written = track.write(buffer, offset, buffer.size - offset)
                if (written <= 0) {
                    Log.w(TAG, "AudioTrack write failed with code $written")
                    releaseTrackSafely(track)
                    return null
                }
                offset += written
            }
            track.setVolume(AudioTrack.getMaxVolume())
            track
        } catch (e: Exception) {
            Log.w(TAG, "Failed creating static AudioTrack", e)
            null
        }
    }

    private fun releaseTrackSafely(track: AudioTrack?) {
        try {
            if (track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.stop()
            }
            track?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Failed releasing AudioTrack", e)
        }
    }

    private fun generateHarmonicBuffer(
        freqHz: Double,
        durationMs: Int,
        volume: Float,
        h2Weight: Double = 0.40,
        h3Weight: Double = 0.20
    ): ShortArray {
        val numSamples = (SAMPLE_RATE * (durationMs / 1000.0)).toInt().coerceAtLeast(1)
        val buffer = ShortArray(numSamples)
        val fadeIn = minOf(150, numSamples / 4).coerceAtLeast(1)
        val fadeOut = minOf(300, numSamples / 3).coerceAtLeast(1)
        val norm = 1.0 + h2Weight + h3Weight
        val baseRad = 2.0 * Math.PI * freqHz / SAMPLE_RATE

        for (i in 0 until numSamples) {
            val phase = baseRad * i
            val sample = (
                sin(phase) +
                    h2Weight * sin(phase * 2.0) +
                    h3Weight * sin(phase * 3.0)
                ) / norm
            val fadeFactor = when {
                i < fadeIn -> i / fadeIn.toDouble()
                i > numSamples - fadeOut -> (numSamples - i) / fadeOut.toDouble()
                else -> 1.0
            }
            buffer[i] = (sample * 32767.0 * volume * fadeFactor).toInt().toShort()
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
        val note1 = generateHarmonicBuffer(784.0, 45, 0.62f, h2Weight = 0.30, h3Weight = 0.10)
        val gap = ShortArray((SAMPLE_RATE * 0.015).toInt())
        val note2 = generateHarmonicBuffer(1174.66, 80, 0.70f, h2Weight = 0.30, h3Weight = 0.10)
        return concatenateToneParts(note1, gap, note2)
    }

    private fun generateCaptureShutterBuffer(): ShortArray {
        val click1 = generateHarmonicBuffer(1200.0, 24, 0.65f, h2Weight = 0.25, h3Weight = 0.0)
        val gap = ShortArray((SAMPLE_RATE * 0.012).toInt())
        val click2 = generateHarmonicBuffer(1600.0, 45, 0.70f, h2Weight = 0.25, h3Weight = 0.0)
        return concatenateToneParts(click1, gap, click2)
    }

    private fun generateSuccessChordBuffer(): ShortArray {
        val c5 = generateHarmonicBuffer(523.25, 80, 0.85f, h2Weight = 0.38, h3Weight = 0.16)
        val e5 = generateHarmonicBuffer(659.25, 80, 0.88f, h2Weight = 0.38, h3Weight = 0.16)
        val g5 = generateHarmonicBuffer(783.99, 140, 0.95f, h2Weight = 0.38, h3Weight = 0.16)
        val gap = ShortArray((SAMPLE_RATE * 0.025).toInt())
        return concatenateToneParts(c5, gap, e5, gap, g5)
    }

    private fun generateErrorBuffer(): ShortArray {
        // Upper harmonics keep error tones crisp above small smartphone speaker low-end rolloff.
        val high = generateHarmonicBuffer(370.0, 110, 0.90f, h2Weight = 0.50, h3Weight = 0.28)
        val gap = ShortArray((SAMPLE_RATE * 0.030).toInt())
        val low = generateHarmonicBuffer(233.08, 170, 0.95f, h2Weight = 0.55, h3Weight = 0.35)
        return concatenateToneParts(high, gap, low)
    }

    companion object {
        private const val TAG = "PcmTonePlayer"
        private const val SAMPLE_RATE = 44100
        private const val DEFAULT_MIN_BUFFER_BYTES = (SAMPLE_RATE / 10) * 2
        private const val PRE_ROLL_MS = 65
        private const val POST_ROLL_MS = 25
        private const val UNSET_USAGE = -1
        private const val LOW_MEDIA_VOLUME_RATIO = 0.20f

        /**
         * Routes app tones through media audio so volume keys, Bluetooth, Jieshuo, and TalkBack
         * coexist reliably, falling back to accessibility usage on API 26+ when media is muted
         * or when a screen reader is active with very low media volume while accessibility volume
         * is raised.
         */
        internal fun selectAudioUsage(
            musicVolume: Int,
            maxMusicVolume: Int = 15,
            accessibilityVolume: Int,
            isScreenReaderActive: Boolean = false,
            sdkInt: Int
        ): Int {
            if (sdkInt < Build.VERSION_CODES.O || accessibilityVolume <= 0) {
                return AudioAttributes.USAGE_MEDIA
            }
            if (musicVolume == 0) {
                return AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
            }
            val isLowMediaVolume = maxMusicVolume > 0 &&
                musicVolume in 1..maxMusicVolume &&
                (musicVolume.toFloat() / maxMusicVolume.toFloat()) <= LOW_MEDIA_VOLUME_RATIO
            return if (isScreenReaderActive && isLowMediaVolume) {
                AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
            } else {
                AudioAttributes.USAGE_MEDIA
            }
        }
    }
}

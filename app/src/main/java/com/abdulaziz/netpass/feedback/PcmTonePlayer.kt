package com.abdulaziz.netpass.feedback

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import com.abdulaziz.netpass.camera.RadarLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

/**
 * Synthesizes harmonic-rich PCM cues in memory, caches them as mono 16-bit WAV files in
 * `cacheDir/netpass_tones/`, and plays them via a single [SoundPool] configured with
 * [AudioAttributes.USAGE_MEDIA] and [AudioAttributes.CONTENT_TYPE_SONIFICATION].
 */
internal class PcmTonePlayer(context: Context) {

    internal enum class Tone(val fileName: String, val priority: Int) {
        RADAR_IDLE("netpass_radar_idle.wav", priority = 0),
        RADAR_FAR("netpass_radar_far.wav", priority = 0),
        RADAR_NEAR("netpass_radar_near.wav", priority = 0),
        HOLD_STILL("netpass_hold_still.wav", priority = 1),
        CAPTURE_SHUTTER("netpass_capture_shutter.wav", priority = 2),
        SUCCESS("netpass_success.wav", priority = 3),
        ERROR("netpass_error.wav", priority = 3)
    }

    private val appContext = context.applicationContext
    private val released = AtomicBoolean(false)

    // Confine SoundPool initialization, load completion state, and playback onto one worker thread.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val audioDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val audioScope = CoroutineScope(audioDispatcher + SupervisorJob())

    private var soundPool: SoundPool? = null
    private var toneCacheDir: File? = null
    private val soundIds = IntArray(Tone.entries.size)
    private val loadedFlags = BooleanArray(Tone.entries.size)
    private val toneIndexBySoundId = HashMap<Int, Int>(Tone.entries.size)
    private var pendingTone: Tone? = null

    init {
        audioScope.launch {
            initializeSoundPool()
        }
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
            pendingTone = null
            toneIndexBySoundId.clear()
            soundIds.fill(0)
            loadedFlags.fill(false)

            val pool = soundPool
            soundPool = null
            try {
                pool?.setOnLoadCompleteListener(null)
                pool?.release()
            } catch (e: Exception) {
                Log.w(TAG, "Failed releasing SoundPool", e)
            }

            try {
                toneCacheDir?.deleteRecursively()
                toneCacheDir = null
            } catch (e: Exception) {
                Log.w(TAG, "Failed cleaning cached WAV directory", e)
            }

            Log.d(TAG, "SoundPool released and cached WAV files cleaned")
            audioScope.cancel()
        }
    }

    private fun initializeSoundPool() {
        if (released.get()) return
        try {
            val pool = SoundPool.Builder()
                .setMaxStreams(MAX_STREAMS)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .build()

            pool.setOnLoadCompleteListener { _, sampleId, status ->
                if (released.get()) return@setOnLoadCompleteListener
                audioScope.launch {
                    if (released.get()) return@launch
                    handleLoadComplete(sampleId, status)
                }
            }

            soundPool = pool

            val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
            toneCacheDir = cacheDir

            for (tone in Tone.entries) {
                if (released.get()) return
                val wavBytes = createToneWavBytes(tone)
                val wavFile = File(cacheDir, tone.fileName)
                FileOutputStream(wavFile).use { out ->
                    out.write(wavBytes)
                }
                val soundId = pool.load(wavFile.absolutePath, 1)
                val index = tone.ordinal
                soundIds[index] = soundId
                if (soundId > 0) {
                    toneIndexBySoundId[soundId] = index
                }
                Log.d(
                    TAG,
                    "SoundPool queuing load: tone=${tone.name} soundId=$soundId bytes=${wavBytes.size} path=${wavFile.absolutePath}"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed initializing SoundPool tones", e)
        }
    }

    private fun handleLoadComplete(sampleId: Int, status: Int) {
        val index = toneIndexBySoundId[sampleId]
        if (index == null) {
            Log.w(TAG, "SoundPool onLoadComplete unknown sampleId=$sampleId status=$status")
            return
        }

        val tone = Tone.entries[index]
        if (status == 0) {
            loadedFlags[index] = true
            Log.d(TAG, "SoundPool loaded: tone=${tone.name} soundId=$sampleId status=$status")

            val pending = pendingTone
            if (pending != null && loadedFlags[pending.ordinal] && soundIds[pending.ordinal] > 0) {
                pendingTone = null
                playLoadedTone(pending)
            }
        } else {
            Log.w(TAG, "SoundPool load failed: tone=${tone.name} soundId=$sampleId status=$status")
            if (pendingTone == tone) {
                pendingTone = null
            }
        }
    }

    private fun playTone(tone: Tone) {
        if (released.get()) return
        audioScope.launch {
            if (released.get()) return@launch
            try {
                val index = tone.ordinal
                val pool = soundPool
                val soundId = soundIds[index]
                if (pool != null && soundId > 0 && loadedFlags[index]) {
                    if (pendingTone?.let { it.priority <= tone.priority } == true) {
                        pendingTone = null
                    }
                    playLoadedTone(tone)
                } else {
                    val updatedPending = selectPendingTone(pendingTone, tone)
                    pendingTone = updatedPending
                    Log.d(
                        TAG,
                        "SoundPool waiting for load: requested=${tone.name} pending=${updatedPending.name} soundId=$soundId loaded=${loadedFlags[index]}"
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "SoundPool playback failed for tone=${tone.name}", e)
            }
        }
    }

    private fun playLoadedTone(tone: Tone) {
        val pool = soundPool ?: return
        val soundId = soundIds[tone.ordinal]
        if (soundId <= 0 || !loadedFlags[tone.ordinal]) return

        val streamId = pool.play(soundId, 1.0f, 1.0f, tone.priority, 0, 1.0f)
        if (streamId != 0) {
            Log.d(TAG, "SoundPool play success: tone=${tone.name} soundId=$soundId streamId=$streamId")
        } else {
            Log.w(TAG, "SoundPool play returned streamId=0: tone=${tone.name} soundId=$soundId")
        }
    }

    companion object {
        private const val TAG = "PcmTonePlayer"
        private const val CACHE_DIR_NAME = "netpass_tones"
        private const val SAMPLE_RATE = 44100
        private const val NUM_CHANNELS = 1
        private const val BITS_PER_SAMPLE = 16
        private const val WAV_HEADER_BYTES = 44
        private const val PRE_ROLL_MS = 40
        private const val POST_ROLL_MS = 20
        private const val MAX_STREAMS = 4

        /**
         * Retains only a single pending tone while SoundPool finishes async loading, preventing
         * radar tick accumulation and ensuring lower-priority ticks never overwrite pending outcome
         * tones such as SUCCESS or ERROR.
         */
        internal fun selectPendingTone(currentPending: Tone?, incoming: Tone): Tone {
            return if (currentPending == null || incoming.priority >= currentPending.priority) {
                incoming
            } else {
                currentPending
            }
        }

        internal fun createToneWavBytes(tone: Tone): ByteArray {
            val core = when (tone) {
                Tone.RADAR_IDLE -> generateHarmonicBuffer(620.0, 24, 0.28f, h2Weight = 0.25, h3Weight = 0.0)
                Tone.RADAR_FAR -> generateHarmonicBuffer(840.0, 24, 0.36f, h2Weight = 0.25, h3Weight = 0.0)
                Tone.RADAR_NEAR -> generateHarmonicBuffer(1120.0, 22, 0.42f, h2Weight = 0.25, h3Weight = 0.0)
                Tone.HOLD_STILL -> generateHoldStillBuffer()
                Tone.CAPTURE_SHUTTER -> generateCaptureShutterBuffer()
                Tone.SUCCESS -> generateSuccessChordBuffer()
                Tone.ERROR -> generateErrorBuffer()
            }
            val padded = padSilence(core)
            return encodeWav(padded, SAMPLE_RATE)
        }

        internal fun encodeWav(samples: ShortArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
            val dataSize = samples.size * 2
            val totalRiffSize = 36 + dataSize
            val byteRate = sampleRate * NUM_CHANNELS * (BITS_PER_SAMPLE / 8)
            val blockAlign = NUM_CHANNELS * (BITS_PER_SAMPLE / 8)
            val wav = ByteArray(WAV_HEADER_BYTES + dataSize)

            // RIFF chunk descriptor
            wav[0] = 'R'.code.toByte()
            wav[1] = 'I'.code.toByte()
            wav[2] = 'F'.code.toByte()
            wav[3] = 'F'.code.toByte()
            writeIntLe(wav, 4, totalRiffSize)
            wav[8] = 'W'.code.toByte()
            wav[9] = 'A'.code.toByte()
            wav[10] = 'V'.code.toByte()
            wav[11] = 'E'.code.toByte()

            // fmt sub-chunk
            wav[12] = 'f'.code.toByte()
            wav[13] = 'm'.code.toByte()
            wav[14] = 't'.code.toByte()
            wav[15] = ' '.code.toByte()
            writeIntLe(wav, 16, 16) // PCM sub-chunk size
            writeShortLe(wav, 20, 1) // AudioFormat = 1 (PCM)
            writeShortLe(wav, 22, NUM_CHANNELS)
            writeIntLe(wav, 24, sampleRate)
            writeIntLe(wav, 28, byteRate)
            writeShortLe(wav, 32, blockAlign)
            writeShortLe(wav, 34, BITS_PER_SAMPLE)

            // data sub-chunk
            wav[36] = 'd'.code.toByte()
            wav[37] = 'a'.code.toByte()
            wav[38] = 't'.code.toByte()
            wav[39] = 'a'.code.toByte()
            writeIntLe(wav, 40, dataSize)

            var offset = WAV_HEADER_BYTES
            for (sample in samples) {
                val intVal = sample.toInt()
                wav[offset++] = (intVal and 0xFF).toByte()
                wav[offset++] = ((intVal ushr 8) and 0xFF).toByte()
            }
            return wav
        }

        private fun writeIntLe(target: ByteArray, offset: Int, value: Int) {
            target[offset] = (value and 0xFF).toByte()
            target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        private fun writeShortLe(target: ByteArray, offset: Int, value: Int) {
            target[offset] = (value and 0xFF).toByte()
            target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        private fun padSilence(core: ShortArray): ShortArray {
            val preSamples = (SAMPLE_RATE * (PRE_ROLL_MS / 1000.0)).toInt()
            val postSamples = (SAMPLE_RATE * (POST_ROLL_MS / 1000.0)).toInt()
            val padded = ShortArray(preSamples + core.size + postSamples)
            System.arraycopy(core, 0, padded, preSamples, core.size)
            return padded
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
    }
}

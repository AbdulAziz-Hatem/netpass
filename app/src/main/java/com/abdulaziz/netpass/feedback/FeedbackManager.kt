package com.abdulaziz.netpass.feedback

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import com.abdulaziz.netpass.camera.RadarLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sin

class FeedbackManager(
    context: Context,
    private var enginePackage: String = ""
) : TextToSpeech.OnInitListener, FeedbackController {

    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null

    @Volatile
    private var isTtsEnabled = false

    @Volatile
    private var isTtsReady = false

    @Volatile
    private var isReleased = false

    @Volatile
    private var directionalLockoutUntilMs = 0L

    private var pendingSpeechRunnable: Runnable? = null
    private var pendingDirectionalRunnable: Runnable? = null
    private var pendingInitialSpeak: Triple<String, String, SpeechPriority>? = null
    private var accessibilityViewRef: WeakReference<View>? = null
    private val utteranceCounter = AtomicInteger(0)

    // Serialize all AudioTrack operations onto a single worker to prevent stop/reload/play races.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val audioDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val audioScope = CoroutineScope(audioDispatcher + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())

    private val accessibilityManager =
        appContext.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { }

    private val focusRequest: AudioFocusRequest? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
        } else {
            null
        }

    val isScreenReaderActive: Boolean
        get() {
            val am = accessibilityManager ?: return false
            if (!am.isEnabled) return false
            return am.isTouchExplorationEnabled ||
                am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).isNotEmpty()
        }

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        vm?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private val sampleRate = 44100
    private val radarIdleBuffer: ShortArray by lazy { generateSineBuffer(620.0, 22, 0.18f) }
    private val radarFarBuffer: ShortArray by lazy { generateSineBuffer(840.0, 22, 0.24f) }
    private val radarNearBuffer: ShortArray by lazy { generateSineBuffer(1080.0, 20, 0.28f) }
    private val holdStillBuffer: ShortArray by lazy { generateHoldStillBuffer() }
    private val captureShutterBuffer: ShortArray by lazy { generateCaptureShutterBuffer() }
    private val errorBuffer: ShortArray by lazy { generateErrorBuffer() }
    private val successBuffer: ShortArray by lazy { generateSuccessChordBuffer() }

    private var radarIdleTrack: AudioTrack? = null
    private var radarFarTrack: AudioTrack? = null
    private var radarNearTrack: AudioTrack? = null
    private var holdStillTrack: AudioTrack? = null
    private var captureShutterTrack: AudioTrack? = null
    private var successTrack: AudioTrack? = null
    private var errorTrack: AudioTrack? = null

    init {
        initAudioTracks()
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
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(buffer.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            track.write(buffer, 0, buffer.size)
            track
        } catch (e: Exception) {
            Log.w(TAG, "Failed creating static AudioTrack", e)
            null
        }
    }

    private fun initAudioTracks() {
        audioScope.launch {
            if (isReleased) return@launch
            radarIdleTrack = createStaticTrack(radarIdleBuffer)
            radarFarTrack = createStaticTrack(radarFarBuffer)
            radarNearTrack = createStaticTrack(radarNearBuffer)
            holdStillTrack = createStaticTrack(holdStillBuffer)
            captureShutterTrack = createStaticTrack(captureShutterBuffer)
            successTrack = createStaticTrack(successBuffer)
            errorTrack = createStaticTrack(errorBuffer)
        }
    }

    private fun getOrRecreateTrack(buffer: ShortArray, currentTrack: AudioTrack?): AudioTrack? {
        if (currentTrack != null && currentTrack.state == AudioTrack.STATE_INITIALIZED) {
            return currentTrack
        }
        releaseTrackSafely(currentTrack)
        return createStaticTrack(buffer)
    }

    private fun playPreloadedTrack(
        buffer: ShortArray,
        trackProvider: () -> AudioTrack?,
        trackUpdater: (AudioTrack?) -> Unit
    ) {
        if (isReleased) return
        audioScope.launch {
            if (isReleased) return@launch
            try {
                val track = getOrRecreateTrack(buffer, trackProvider())
                trackUpdater(track)
                if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                    try {
                        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            track.stop()
                        }
                        track.reloadStaticData()
                        track.play()
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "AudioTrack reload failed, recreating static track", e)
                        releaseTrackSafely(track)
                        val freshTrack = createStaticTrack(buffer)
                        trackUpdater(freshTrack)
                        freshTrack?.play()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack playback failed", e)
            }
        }
    }

    private fun initTts(pkg: String) {
        shutdownTts()
        enginePackage = pkg
        if (isReleased) return

        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = abandonDuckFocus()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = abandonDuckFocus()
            override fun onError(utteranceId: String?, errorCode: Int) = abandonDuckFocus()
            override fun onStop(utteranceId: String?, interrupted: Boolean) = abandonDuckFocus()
        }

        val instance = if (pkg.isNotEmpty()) {
            TextToSpeech(appContext, this, pkg)
        } else {
            TextToSpeech(appContext, this)
        }
        instance.setOnUtteranceProgressListener(listener)
        tts = instance
    }

    private fun shutdownTts() {
        isTtsReady = false
        pendingInitialSpeak = null
        abandonDuckFocus()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "Error resetting TTS instance", e)
        } finally {
            tts = null
        }
    }

    override fun setTtsEnabled(enabled: Boolean) {
        if (isReleased) return
        isTtsEnabled = enabled
        if (enabled && tts == null) {
            initTts(enginePackage)
        } else if (!enabled && tts != null) {
            shutdownTts()
        }
    }

    override fun setEngine(pkg: String) {
        if (isReleased || pkg == enginePackage) return
        enginePackage = pkg
        if (isTtsEnabled) {
            initTts(pkg)
        }
    }

    override fun attachAccessibilityView(view: View) {
        accessibilityViewRef = WeakReference(view)
    }

    override fun detachAccessibilityView(view: View) {
        if (accessibilityViewRef?.get() === view) {
            accessibilityViewRef = null
        }
    }

    override fun getInstalledEngines(): List<TtsEngineItem> {
        val pm = appContext.packageManager
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        val fromPackageManager = try {
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentServices(intent, 0)
            }
            resolveInfos.mapNotNull { info ->
                val pkg = info.serviceInfo?.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
                TtsEngineItem(pkg, label)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying TTS services via PackageManager", e)
            emptyList()
        }

        val fromTts = try {
            tts?.engines?.map { TtsEngineItem(it.name, it.label) } ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying installed TTS engines", e)
            emptyList()
        }

        return (fromTts + fromPackageManager)
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }
    }

    override fun onInit(status: Int) {
        if (isReleased) return
        if (status == TextToSpeech.SUCCESS) {
            val defaultLocale = Locale.getDefault()
            val targetLocale = when (defaultLocale.language) {
                "ar", "en" -> defaultLocale
                else -> Locale.forLanguageTag("ar")
            }
            tts?.language = targetLocale
            isTtsReady = true
            pendingInitialSpeak?.let { (text, voiceName, priority) ->
                pendingInitialSpeak = null
                mainHandler.post {
                    if (!isReleased && isTtsEnabled) {
                        dispatchSpeechInternal(text, useAppTts = true, voiceName = voiceName, priority = priority)
                    }
                }
            }
        }
    }

    override fun speak(
        text: String,
        enabled: Boolean,
        voiceName: String,
        priority: SpeechPriority,
        delayMs: Long
    ) {
        if (isReleased || text.isBlank()) return

        val now = SystemClock.elapsedRealtime()
        when (priority) {
            SpeechPriority.DIRECTIONAL_REPLACE -> {
                if (now < directionalLockoutUntilMs) return
            }

            SpeechPriority.LOCK_INTERRUPT -> {
                pendingDirectionalRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingDirectionalRunnable = null
                directionalLockoutUntilMs = now + 1100L
            }

            SpeechPriority.CRITICAL_FLUSH -> {
                pendingDirectionalRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingDirectionalRunnable = null
                pendingSpeechRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingSpeechRunnable = null
                directionalLockoutUntilMs = now + 2200L
            }
        }

        val runnable = Runnable {
            dispatchSpeechInternal(text, useAppTts = enabled, voiceName = voiceName, priority = priority)
        }

        if (priority == SpeechPriority.DIRECTIONAL_REPLACE) {
            pendingDirectionalRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingDirectionalRunnable = runnable
        } else {
            pendingSpeechRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingSpeechRunnable = runnable
        }

        if (delayMs > 0L) {
            mainHandler.postDelayed(runnable, delayMs)
        } else if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run()
        } else {
            mainHandler.post(runnable)
        }
    }

    private fun dispatchSpeechInternal(
        text: String,
        useAppTts: Boolean,
        voiceName: String,
        priority: SpeechPriority
    ) {
        if (isReleased) return

        if (useAppTts) {
            if (!isTtsEnabled) {
                setTtsEnabled(true)
            }
            if (!isTtsReady) {
                pendingInitialSpeak = Triple(text, voiceName, priority)
                return
            }
            tts?.let { engine ->
                if (voiceName.isNotEmpty()) {
                    val found = engine.voices?.find { it.name == voiceName }
                    if (found != null) engine.voice = found
                }
                requestDuckFocus()
                val utteranceId = "NetPass_${utteranceCounter.incrementAndGet()}"
                engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            }
        } else if (isScreenReaderActive) {
            val view = accessibilityViewRef?.get()
            if (view != null && view.isAttachedToWindow) {
                announceViaView(view, text)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun announceViaView(view: View, text: String) {
        try {
            view.announceForAccessibility(text)
        } catch (e: Exception) {
            Log.w(TAG, "Failed dispatching View.announceForAccessibility", e)
        }
    }

    private fun requestDuckFocus() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.requestAudioFocus(it) }
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "AudioFocus request failed", e)
        }
    }

    private fun abandonDuckFocus() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
        } catch (e: Exception) {
            Log.w(TAG, "AudioFocus abandon failed", e)
        }
    }

    override fun showToast(message: String) {
        if (isReleased || message.isBlank()) return
        mainHandler.post {
            Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun getAvailableVoices(): List<Voice> {
        return try {
            tts?.voices
                ?.filter { it.locale.language.startsWith("ar") || it.locale.language.startsWith("en") }
                ?.sortedBy { it.name }
                ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying TTS voices", e)
            emptyList()
        }
    }

    private fun generateSineBuffer(freqHz: Double, durationMs: Int, volume: Float): ShortArray {
        val numSamples = (sampleRate * (durationMs / 1000.0)).toInt().coerceAtLeast(1)
        val buffer = ShortArray(numSamples)
        val fadeIn = minOf(150, numSamples / 3).coerceAtLeast(1)
        val fadeOut = minOf(300, numSamples / 3).coerceAtLeast(1)
        for (i in 0 until numSamples) {
            val angle = 2.0 * Math.PI * i / (sampleRate / freqHz)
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
        val gap = ShortArray((sampleRate * 0.015).toInt())
        val note2 = generateSineBuffer(1046.5, 75, 0.48f)
        return concatenateToneParts(note1, gap, note2)
    }

    private fun generateCaptureShutterBuffer(): ShortArray {
        val click1 = generateSineBuffer(1200.0, 22, 0.45f)
        val gap = ShortArray((sampleRate * 0.015).toInt())
        val click2 = generateSineBuffer(1568.0, 45, 0.50f)
        return concatenateToneParts(click1, gap, click2)
    }

    private fun generateSuccessChordBuffer(): ShortArray {
        val c5 = generateSineBuffer(523.25, 90, 0.6f)
        val e5 = generateSineBuffer(659.25, 90, 0.65f)
        val g5 = generateSineBuffer(783.99, 180, 0.7f)
        val gap = ShortArray((sampleRate * 0.05).toInt())
        return concatenateToneParts(c5, gap, e5, gap, g5)
    }

    private fun generateErrorBuffer(): ShortArray {
        val high = generateSineBuffer(280.0, 110, 0.75f)
        val gap = ShortArray((sampleRate * 0.04).toInt())
        val low = generateSineBuffer(130.0, 190, 0.8f)
        return concatenateToneParts(high, gap, low)
    }

    override fun playSuccessChord() {
        playPreloadedTrack(successBuffer, { successTrack }, { successTrack = it })
    }

    override fun playErrorTone() {
        playPreloadedTrack(errorBuffer, { errorTrack }, { errorTrack = it })
    }

    override fun playRadarTick(level: RadarLevel) {
        when (level) {
            RadarLevel.IDLE ->
                playPreloadedTrack(radarIdleBuffer, { radarIdleTrack }, { radarIdleTrack = it })
            RadarLevel.TRACKING_FAR ->
                playPreloadedTrack(radarFarBuffer, { radarFarTrack }, { radarFarTrack = it })
            RadarLevel.TRACKING_NEAR ->
                playPreloadedTrack(radarNearBuffer, { radarNearTrack }, { radarNearTrack = it })
            RadarLevel.LOCKING -> Unit
        }
    }

    override fun playHoldStillCue() {
        playPreloadedTrack(holdStillBuffer, { holdStillTrack }, { holdStillTrack = it })
    }

    override fun playCaptureShutter() {
        playPreloadedTrack(captureShutterBuffer, { captureShutterTrack }, { captureShutterTrack = it })
    }

    override fun vibrateSuccess() {
        vibrateWaveform(longArrayOf(0, 90, 60, 160))
    }

    override fun vibrateError() {
        vibrateWaveform(longArrayOf(0, 220, 80, 220, 80, 220))
    }

    override fun vibrateHoldStill() {
        vibrateWaveform(longArrayOf(0, 35, 45, 45))
    }

    override fun vibrateFound() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator?.vibrate(VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(70)
        }
    }

    private fun vibrateWaveform(timings: LongArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator?.vibrate(VibrationEffect.createWaveform(timings, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(timings, -1)
        }
    }

    private fun releaseTrackSafely(track: AudioTrack?) {
        try {
            track?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Failed releasing AudioTrack", e)
        }
    }

    override fun release() {
        if (isReleased) return
        isReleased = true
        mainHandler.removeCallbacksAndMessages(null)
        accessibilityViewRef = null
        shutdownTts()
        audioScope.launch {
            releaseTrackSafely(radarIdleTrack); radarIdleTrack = null
            releaseTrackSafely(radarFarTrack); radarFarTrack = null
            releaseTrackSafely(radarNearTrack); radarNearTrack = null
            releaseTrackSafely(holdStillTrack); holdStillTrack = null
            releaseTrackSafely(captureShutterTrack); captureShutterTrack = null
            releaseTrackSafely(successTrack); successTrack = null
            releaseTrackSafely(errorTrack); errorTrack = null
            audioScope.cancel()
        }
    }

    companion object {
        private const val TAG = "FeedbackManager"
    }
}

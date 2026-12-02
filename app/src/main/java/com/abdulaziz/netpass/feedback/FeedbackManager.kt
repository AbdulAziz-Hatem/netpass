package com.abdulaziz.netpass.feedback

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import com.abdulaziz.netpass.camera.RadarLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class FeedbackManager(
    context: Context,
    private var enginePackage: String = ""
) : FeedbackController {

    private val appContext = context.applicationContext
    private val accessibilityManager =
        appContext.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val tonePlayer = PcmTonePlayer(
        context = appContext,
        isScreenReaderActive = { isScreenReaderActive }
    )
    private val hapticHelper = HapticHelper(appContext)

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isTtsEnabled = false

    @Volatile
    private var isTtsReady = false

    private val released = AtomicBoolean(false)
    private val isReleased: Boolean
        get() = released.get()

    @Volatile
    private var ttsGeneration = 0L
    private var lastTtsInitFailureMs = 0L
    private var activeUtteranceId: String? = null
    private var directionalLockoutUntilMs = 0L
    private var pendingSpeechRunnable: Runnable? = null
    private var pendingDirectionalRunnable: Runnable? = null
    private var pendingInitialSpeak: Triple<String, String, SpeechPriority>? = null

    private val screenReaderAnnouncerRef = AtomicReference<((String) -> Unit)?>(null)
    private val utteranceCounter = AtomicInteger(0)
    private val _availableVoicesFlow = MutableStateFlow<List<TtsVoiceItem>>(emptyList())
    override val availableVoicesFlow: StateFlow<List<TtsVoiceItem>> = _availableVoicesFlow.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())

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

    private inline fun runOnMainThread(crossinline action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post { action() }
        }
    }

    // Must only be called on the main thread.
    private fun initTts(pkg: String) {
        shutdownTts()
        enginePackage = pkg
        if (isReleased) return

        val expectedGeneration = ttsGeneration
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = abandonDuckFocusForUtterance(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = abandonDuckFocusForUtterance(utteranceId)
            override fun onError(utteranceId: String?, errorCode: Int) = abandonDuckFocusForUtterance(utteranceId)
            override fun onStop(utteranceId: String?, interrupted: Boolean) = abandonDuckFocusForUtterance(utteranceId)
        }

        val initListener = TextToSpeech.OnInitListener { status ->
            runOnMainThread {
                handleTtsInit(status, expectedGeneration)
            }
        }

        val instance = if (pkg.isNotEmpty()) {
            TextToSpeech(appContext, initListener, pkg)
        } else {
            TextToSpeech(appContext, initListener)
        }
        instance.setOnUtteranceProgressListener(listener)
        tts = instance
    }

    // Must only be called on the main thread.
    private fun shutdownTts() {
        ttsGeneration++
        isTtsReady = false
        pendingInitialSpeak = null
        activeUtteranceId = null
        _availableVoicesFlow.value = emptyList()
        abandonDuckFocus()
        val current = tts
        tts = null
        try {
            current?.stop()
            current?.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "Error resetting TTS instance", e)
        }
    }

    // Must only be called on the main thread.
    private fun handleTtsInit(status: Int, expectedGeneration: Long) {
        if (isReleased || !isTtsEnabled || expectedGeneration != ttsGeneration) return
        val engine = tts ?: return
        if (status == TextToSpeech.SUCCESS) {
            lastTtsInitFailureMs = 0L
            val defaultLocale = Locale.getDefault()
            val targetLocale = when (defaultLocale.language) {
                "ar", "en" -> defaultLocale
                else -> Locale.forLanguageTag("ar")
            }
            engine.language = targetLocale
            isTtsReady = true
            _availableVoicesFlow.value = queryAvailableVoices(engine)
            pendingInitialSpeak?.let { (text, voiceName, priority) ->
                pendingInitialSpeak = null
                dispatchSpeechInternal(text, useAppTts = true, voiceName = voiceName, priority = priority)
            }
        } else {
            Log.w(TAG, "TTS initialization failed with status=$status")
            lastTtsInitFailureMs = SystemClock.elapsedRealtime()
            shutdownTts()
        }
    }

    override fun setTtsEnabled(enabled: Boolean) {
        if (isReleased) return
        runOnMainThread {
            if (isReleased) return@runOnMainThread
            isTtsEnabled = enabled
            if (enabled && tts == null) {
                lastTtsInitFailureMs = 0L
                initTts(enginePackage)
            } else if (!enabled && tts != null) {
                shutdownTts()
            }
        }
    }

    override fun setEngine(pkg: String) {
        if (isReleased) return
        runOnMainThread {
            if (isReleased || pkg == enginePackage) return@runOnMainThread
            enginePackage = pkg
            lastTtsInitFailureMs = 0L
            if (isTtsEnabled) {
                initTts(pkg)
            }
        }
    }

    override fun registerScreenReaderAnnouncer(announcer: (String) -> Unit) {
        if (isReleased) return
        screenReaderAnnouncerRef.set(announcer)
    }

    override fun unregisterScreenReaderAnnouncer(announcer: (String) -> Unit) {
        screenReaderAnnouncerRef.compareAndSet(announcer, null)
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
            tts?.engines?.mapNotNull { engine ->
                val pkg = engine.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val label = engine.label?.takeIf { it.isNotBlank() } ?: pkg
                TtsEngineItem(pkg, label)
            } ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying installed TTS engines", e)
            emptyList()
        }

        return (fromTts + fromPackageManager)
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }
    }

    override fun speak(
        text: String,
        enabled: Boolean,
        voiceName: String,
        priority: SpeechPriority,
        delayMs: Long
    ) {
        if (isReleased || text.isBlank()) return

        runOnMainThread {
            if (isReleased) return@runOnMainThread
            val now = SystemClock.elapsedRealtime()
            when (priority) {
                SpeechPriority.DIRECTIONAL_REPLACE -> {
                    if (now < directionalLockoutUntilMs) return@runOnMainThread
                }

                SpeechPriority.LOCK_INTERRUPT -> {
                    pendingDirectionalRunnable?.let { mainHandler.removeCallbacks(it) }
                    pendingDirectionalRunnable = null
                    directionalLockoutUntilMs = now + 550L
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
            } else {
                runnable.run()
            }
        }
    }

    // Must only be called on the main thread.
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
            } else if (tts == null) {
                val now = SystemClock.elapsedRealtime()
                if (lastTtsInitFailureMs == 0L || now - lastTtsInitFailureMs >= TTS_INIT_RETRY_COOLDOWN_MS) {
                    initTts(enginePackage)
                }
            }
            if (!isTtsReady) {
                if (tts != null) {
                    pendingInitialSpeak = Triple(text, voiceName, priority)
                }
                return
            }
            tts?.let { engine ->
                if (voiceName.isNotEmpty()) {
                    val found = engine.voices?.find { it.name == voiceName }
                    if (found != null) engine.voice = found
                }
                val utteranceId = "NetPass_${utteranceCounter.incrementAndGet()}"
                activeUtteranceId = utteranceId
                requestDuckFocus()
                val speakStatus = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                if (speakStatus == TextToSpeech.ERROR) {
                    activeUtteranceId = null
                    abandonDuckFocus()
                }
            }
        } else if (isScreenReaderActive) {
            try {
                screenReaderAnnouncerRef.get()?.invoke(text)
            } catch (e: Exception) {
                Log.w(TAG, "Failed dispatching screen-reader announcement", e)
            }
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

    private fun abandonDuckFocusForUtterance(utteranceId: String?) {
        runOnMainThread {
            if (utteranceId != null && utteranceId == activeUtteranceId) {
                activeUtteranceId = null
                abandonDuckFocus()
            }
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
        runOnMainThread {
            if (!isReleased) {
                Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun getAvailableVoices(): List<TtsVoiceItem> {
        if (isReleased) {
            _availableVoicesFlow.value = emptyList()
            return emptyList()
        }
        val expectedGeneration = ttsGeneration
        val engine = tts
        val voices = if (isTtsReady && engine != null) queryAvailableVoices(engine) else emptyList()
        if (!isReleased && isTtsReady && expectedGeneration == ttsGeneration) {
            _availableVoicesFlow.value = voices
            return voices
        }
        return emptyList()
    }

    private fun queryAvailableVoices(engine: TextToSpeech?): List<TtsVoiceItem> {
        return try {
            engine?.voices
                ?.filter { it.locale.language.startsWith("ar") || it.locale.language.startsWith("en") }
                ?.sortedBy { it.name }
                ?.map { voice ->
                    TtsVoiceItem(
                        name = voice.name,
                        languageCode = voice.locale.language,
                        displayLanguage = voice.locale.displayLanguage
                    )
                }
                ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying TTS voices", e)
            emptyList()
        }
    }

    override fun playSuccessChord() {
        prepareForOutcomeCue()
        tonePlayer.playSuccessChord()
    }

    override fun playErrorTone() {
        prepareForOutcomeCue()
        tonePlayer.playErrorTone()
    }

    override fun playRadarTick(level: RadarLevel) = tonePlayer.playRadarTick(level)

    override fun playHoldStillCue() = tonePlayer.playHoldStillCue()

    override fun playCaptureShutter() {
        prepareForOutcomeCue()
        tonePlayer.playCaptureShutter()
    }

    private fun prepareForOutcomeCue() {
        if (isReleased) return
        runOnMainThread {
            if (isReleased) return@runOnMainThread
            pendingDirectionalRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingDirectionalRunnable = null
            pendingSpeechRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingSpeechRunnable = null
            pendingInitialSpeak = null
            directionalLockoutUntilMs = SystemClock.elapsedRealtime() + OUTCOME_DIRECTIONAL_LOCKOUT_MS
            val currentUtterance = activeUtteranceId
            activeUtteranceId = null
            if (currentUtterance != null) {
                abandonDuckFocus()
            }
            try {
                tts?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping active TTS before outcome cue", e)
            }
        }
    }

    override fun vibrateSuccess() = hapticHelper.vibrateSuccess()

    override fun vibrateError() = hapticHelper.vibrateError()

    override fun vibrateHoldStill() = hapticHelper.vibrateHoldStill()

    override fun vibrateFound() = hapticHelper.vibrateFound()

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        screenReaderAnnouncerRef.set(null)
        tonePlayer.release()
        runOnMainThread {
            mainHandler.removeCallbacksAndMessages(null)
            pendingDirectionalRunnable = null
            pendingSpeechRunnable = null
            shutdownTts()
        }
    }

    companion object {
        private const val TAG = "FeedbackManager"
        private const val TTS_INIT_RETRY_COOLDOWN_MS = 5000L
        private const val OUTCOME_DIRECTIONAL_LOCKOUT_MS = 800L
    }
}

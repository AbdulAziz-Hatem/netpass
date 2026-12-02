package com.abdulaziz.netpass.feedback

import com.abdulaziz.netpass.camera.RadarLevel
import kotlinx.coroutines.flow.StateFlow

data class TtsEngineItem(val packageName: String, val label: String)

data class TtsVoiceItem(
    val name: String,
    val languageCode: String,
    val displayLanguage: String
)

enum class SpeechPriority {
    DIRECTIONAL_REPLACE,
    LOCK_INTERRUPT,
    CRITICAL_FLUSH
}

interface FeedbackController {
    val availableVoicesFlow: StateFlow<List<TtsVoiceItem>>
    fun setEngine(pkg: String)
    fun setTtsEnabled(enabled: Boolean)
    fun registerScreenReaderAnnouncer(announcer: (String) -> Unit)
    fun unregisterScreenReaderAnnouncer(announcer: (String) -> Unit)
    fun getInstalledEngines(): List<TtsEngineItem>
    fun getAvailableVoices(): List<TtsVoiceItem>
    fun speak(
        text: String,
        enabled: Boolean,
        voiceName: String = "",
        priority: SpeechPriority = SpeechPriority.CRITICAL_FLUSH,
        delayMs: Long = 0L
    )
    fun showToast(message: String)
    fun playSuccessChord()
    fun playErrorTone()
    fun playRadarTick(level: RadarLevel = RadarLevel.IDLE)
    fun playHoldStillCue()
    fun playCaptureShutter()
    fun vibrateSuccess()
    fun vibrateError()
    fun vibrateFound()
    fun vibrateHoldStill()
    fun release()
}

package com.abdulaziz.netpass.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.camera.RadarLevel
import com.abdulaziz.netpass.camera.ScanGuidanceEvent
import com.abdulaziz.netpass.data.local.PreferencesRepository
import com.abdulaziz.netpass.di.AppContainer
import com.abdulaziz.netpass.domain.StringResolver
import com.abdulaziz.netpass.domain.VoucherValidator
import com.abdulaziz.netpass.feedback.FeedbackController
import com.abdulaziz.netpass.feedback.SpeechPriority
import com.abdulaziz.netpass.model.AppSettings
import com.abdulaziz.netpass.model.AppTab
import com.abdulaziz.netpass.model.UiStatusSeverity
import com.abdulaziz.netpass.network.HotspotAuthClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

class MainViewModel(
    private val preferencesRepository: PreferencesRepository,
    private val authClient: HotspotAuthClient,
    feedbackFactory: (String) -> FeedbackController,
    private val stringResolver: StringResolver,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val feedback: FeedbackController = feedbackFactory("")
    private val guidanceMapper = ScanGuidanceMapper(stringResolver)

    private var hasAppliedInitialRoute = false
    private var lastAppliedEngine: String? = null
    private var lastAppliedVoiceEnabled: Boolean? = null
    private var loginJob: Job? = null

    init {
        viewModelScope.launch {
            combine(
                preferencesRepository.settingsFlow,
                preferencesRepository.historyFlow
            ) { settings, history ->
                settings to history
            }.collect { (settings, history) ->
                if (lastAppliedEngine != settings.selectedTtsEngine) {
                    lastAppliedEngine = settings.selectedTtsEngine
                    feedback.setEngine(settings.selectedTtsEngine)
                }
                if (lastAppliedVoiceEnabled != settings.voiceAnnounce) {
                    lastAppliedVoiceEnabled = settings.voiceAnnounce
                    feedback.setTtsEnabled(settings.voiceAnnounce)
                }

                _uiState.update { current ->
                    val targetDestination = if (!hasAppliedInitialRoute) {
                        hasAppliedInitialRoute = true
                        if (settings.isFirstLaunch) AppDestination.Welcome else AppDestination.Main
                    } else {
                        current.destination
                    }
                    current.copy(
                        isInitialized = true,
                        settings = settings,
                        history = history,
                        destination = targetDestination
                    )
                }
            }
        }

        refreshActiveGateway()
    }

    fun refreshActiveGateway() {
        viewModelScope.launch(ioDispatcher) {
            val gateway = authClient.getActiveGatewayIp()
            _uiState.update { it.copy(activeWifiGateway = gateway) }
        }
    }

    fun completeOnboarding() {
        _uiState.update { it.copy(destination = AppDestination.Main) }
        viewModelScope.launch {
            preferencesRepository.markOnboardingCompleted()
        }
    }

    fun openOnboarding() {
        _uiState.update {
            it.copy(
                destination = AppDestination.Welcome,
                isScanning = false,
                torchEnabled = false,
                cameraOverlayStatus = ""
            )
        }
    }

    fun openAbout() {
        _uiState.update {
            it.copy(
                destination = AppDestination.About,
                isScanning = false,
                torchEnabled = false,
                cameraOverlayStatus = ""
            )
        }
    }

    fun closeAbout() {
        _uiState.update { it.copy(destination = AppDestination.Main) }
    }

    fun selectTab(tab: AppTab) {
        _uiState.update { it.copy(currentTab = tab) }
        if (tab == AppTab.SETTINGS) {
            refreshActiveGateway()
        }
    }

    fun toggleDarkTheme() {
        updateSettings { it.copy(isDarkTheme = !it.isDarkTheme) }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            preferencesRepository.updateSettings(transform)
        }
    }

    fun selectTtsEngine(packageName: String, label: String) {
        lastAppliedEngine = packageName
        feedback.setEngine(packageName)
        _uiState.update { current ->
            current.copy(
                settings = current.settings.copy(
                    selectedTtsEngine = packageName,
                    selectedVoiceName = ""
                )
            )
        }
        updateSettings { it.copy(selectedTtsEngine = packageName, selectedVoiceName = "") }
        val announcement = if (packageName.isEmpty()) {
            stringResolver.get(R.string.msg_tts_switched_default)
        } else {
            stringResolver.get(R.string.msg_tts_switched_engine, label)
        }
        announceFeedback(announcement, priority = SpeechPriority.CRITICAL_FLUSH)
    }

    fun selectTtsVoice(voiceName: String, displayLabel: String) {
        _uiState.update { current ->
            current.copy(
                settings = current.settings.copy(selectedVoiceName = voiceName)
            )
        }
        updateSettings { it.copy(selectedVoiceName = voiceName) }
        val announcement = stringResolver.get(R.string.msg_tts_switched_voice, displayLabel)
        announceFeedback(announcement, priority = SpeechPriority.CRITICAL_FLUSH)
    }

    fun testVoiceFeedback() {
        val sample = stringResolver.get(R.string.tts_test_sample)
        announceFeedback(sample, priority = SpeechPriority.CRITICAL_FLUSH)
    }

    fun resetDefaults() {
        viewModelScope.launch {
            preferencesRepository.resetDefaults()
        }
    }

    fun onPinChange(rawInput: String) {
        val digits = VoucherValidator.normalizeToAsciiDigits(rawInput)
        _uiState.update { it.copy(pinText = digits) }
    }

    fun startScanning() {
        if (_uiState.value.isLoggingIn) return
        _uiState.update {
            it.copy(
                isScanning = true,
                isCameraSleeping = false,
                torchEnabled = false,
                userManuallyDisabledTorch = false,
                currentZoom = 1.0f,
                radarLevel = RadarLevel.IDLE,
                cameraOverlayStatus = stringResolver.get(R.string.scan_overlay_status_idle)
            )
        }
        announceFeedback(
            spokenMessage = stringResolver.get(R.string.msg_camera_started),
            priority = SpeechPriority.CRITICAL_FLUSH
        )
    }

    fun resumeScanningFromSleep() {
        if (!_uiState.value.isScanning || !_uiState.value.isCameraSleeping) return
        _uiState.update {
            it.copy(
                isCameraSleeping = false,
                torchEnabled = false,
                userManuallyDisabledTorch = false,
                radarLevel = RadarLevel.IDLE,
                userInteractionCounter = it.userInteractionCounter + 1,
                cameraOverlayStatus = stringResolver.get(R.string.scan_overlay_status_idle)
            )
        }
        announceFeedback(
            spokenMessage = stringResolver.get(R.string.msg_camera_started),
            priority = SpeechPriority.CRITICAL_FLUSH
        )
    }

    fun onCameraUserInteraction() {
        val state = _uiState.value
        if (!state.isScanning || state.isCameraSleeping) return
        _uiState.update { it.copy(userInteractionCounter = it.userInteractionCounter + 1) }
    }

    fun stopScanning() {
        val state = _uiState.value
        if (state.isScanning || state.isCameraSleeping || state.torchEnabled || state.currentZoom != 1.0f) {
            _uiState.update {
                it.copy(
                    isScanning = false,
                    isCameraSleeping = false,
                    torchEnabled = false,
                    currentZoom = 1.0f,
                    radarLevel = RadarLevel.IDLE,
                    cameraOverlayStatus = ""
                )
            }
        }
    }

    fun onCameraPermissionResult(isGranted: Boolean) {
        if (isGranted) {
            startScanning()
        } else {
            announceFeedback(
                spokenMessage = stringResolver.get(R.string.msg_camera_permission_denied),
                priority = SpeechPriority.CRITICAL_FLUSH
            )
            _uiState.update { it.copy(showPermissionRationaleDialog = true) }
        }
    }

    fun dismissPermissionRationale() {
        _uiState.update { it.copy(showPermissionRationaleDialog = false) }
    }

    fun toggleTorch() {
        val nextTorchState = !_uiState.value.torchEnabled
        _uiState.update {
            it.copy(
                torchEnabled = nextTorchState,
                userManuallyDisabledTorch = !nextTorchState,
                userInteractionCounter = it.userInteractionCounter + 1
            )
        }
        val msg = stringResolver.get(
            if (nextTorchState) R.string.msg_torch_on else R.string.msg_torch_off
        )
        updateCameraStatusAndAnnounce(msg, SpeechPriority.LOCK_INTERRUPT)
    }

    fun onLowLightDetected() {
        val state = _uiState.value
        if (!state.isScanning || state.isCameraSleeping || state.torchEnabled || state.userManuallyDisabledTorch) return
        _uiState.update { it.copy(torchEnabled = true) }
        updateCameraStatusAndAnnounce(
            message = stringResolver.get(R.string.msg_low_light_torch_on),
            priority = SpeechPriority.LOCK_INTERRUPT
        )
    }

    fun toggleZoom() {
        val newZoom = if (_uiState.value.currentZoom >= 1.8f) 1.0f else 2.0f
        _uiState.update {
            it.copy(
                currentZoom = newZoom,
                userInteractionCounter = it.userInteractionCounter + 1
            )
        }
        val zoomMsg = stringResolver.get(
            if (newZoom >= 1.8f) R.string.msg_zoom_macro else R.string.msg_zoom_normal
        )
        updateCameraStatusAndAnnounce(zoomMsg, SpeechPriority.LOCK_INTERRUPT)
    }

    fun requestInstantCapture() {
        _uiState.update {
            it.copy(
                instantCaptureCounter = it.instantCaptureCounter + 1,
                userInteractionCounter = it.userInteractionCounter + 1
            )
        }
        feedback.vibrateFound()
        updateCameraStatusAndAnnounce(
            message = stringResolver.get(R.string.msg_instant_capture_start),
            priority = SpeechPriority.LOCK_INTERRUPT
        )
    }

    fun onRadarLevelChanged(level: RadarLevel) {
        val state = _uiState.value
        if (state.isScanning && !state.isCameraSleeping) {
            _uiState.update { it.copy(radarLevel = level) }
        }
    }

    fun onGuidanceEvent(event: ScanGuidanceEvent) {
        val state = _uiState.value
        if (!state.isScanning && event != ScanGuidanceEvent.IdleTimeout) return
        if (state.isCameraSleeping && event != ScanGuidanceEvent.IdleTimeout) return

        val (message, priority) = guidanceMapper.map(event)

        when (event) {
            ScanGuidanceEvent.HoldStillLocking -> {
                feedback.playHoldStillCue()
                feedback.vibrateHoldStill()
                updateCameraStatusAndAnnounce(message, priority)
            }

            ScanGuidanceEvent.HoldStillNudge -> {
                feedback.vibrateHoldStill()
                updateCameraStatusAndAnnounce(message, priority)
            }

            ScanGuidanceEvent.InstantCaptureEmpty -> {
                feedback.playErrorTone()
                updateCameraStatusAndAnnounce(message, priority, delayMs = 390L)
            }

            ScanGuidanceEvent.IdleTimeout -> {
                if (!state.isScanning || state.isCameraSleeping) return
                _uiState.update {
                    it.copy(
                        isCameraSleeping = true,
                        torchEnabled = false,
                        radarLevel = RadarLevel.IDLE,
                        cameraOverlayStatus = ""
                    )
                }
                feedback.playCaptureShutter()
                announceFeedback(message, priority = priority, delayMs = 200L)
            }

            ScanGuidanceEvent.SearchingIdle,
            is ScanGuidanceEvent.CardDetected,
            is ScanGuidanceEvent.Aligning,
            ScanGuidanceEvent.CardLost,
            ScanGuidanceEvent.BlankCardBackHint -> {
                updateCameraStatusAndAnnounce(message, priority)
            }
        }
    }

    fun onRadarPulse(level: RadarLevel) {
        feedback.playRadarTick(level)
    }

    fun onPinDetected(detectedPin: String) {
        val state = _uiState.value
        val autoLogin = state.settings.autoLoginOnScan
        if (autoLogin && state.isLoggingIn) {
            _uiState.update {
                it.copy(
                    isScanning = false,
                    isCameraSleeping = false,
                    torchEnabled = false,
                    currentZoom = 1.0f,
                    radarLevel = RadarLevel.IDLE,
                    cameraOverlayStatus = ""
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                pinText = detectedPin,
                isScanning = false,
                isCameraSleeping = false,
                torchEnabled = false,
                currentZoom = 1.0f,
                radarLevel = RadarLevel.IDLE,
                cameraOverlayStatus = ""
            )
        }
        feedback.vibrateFound()

        if (autoLogin) {
            feedback.playCaptureShutter()
            executeLogin(detectedPin, fromAutoScan = true)
        } else {
            feedback.playSuccessChord()
            val isArabic = Locale.getDefault().language == "ar"
            val spokenPin = VoucherValidator.formatPinForSpeech(detectedPin, isArabic)
            _uiState.update {
                it.copy(
                    statusText = stringResolver.get(R.string.msg_captured_manual_visual, detectedPin),
                    statusSeverity = UiStatusSeverity.SUCCESS
                )
            }
            announceFeedback(
                spokenMessage = stringResolver.get(R.string.msg_captured_manual_spoken, spokenPin),
                priority = SpeechPriority.CRITICAL_FLUSH,
                delayMs = 430L
            )
        }
    }

    fun executeLogin(pinToLogin: String, fromAutoScan: Boolean = false) {
        val state = _uiState.value
        if (state.isLoggingIn) return

        val clean = VoucherValidator.normalizeToAsciiDigits(pinToLogin)
        if (clean.length < state.settings.minLen) {
            val alertMsg = if (clean.isEmpty()) {
                stringResolver.get(R.string.msg_pin_empty)
            } else {
                stringResolver.get(R.string.msg_pin_incomplete, state.settings.minLen)
            }
            _uiState.update {
                it.copy(
                    statusText = alertMsg,
                    statusSeverity = UiStatusSeverity.ERROR
                )
            }
            feedback.playErrorTone()
            feedback.vibrateError()
            announceFeedback(alertMsg, priority = SpeechPriority.CRITICAL_FLUSH, delayMs = 390L)
            return
        }

        val startAnnouncement = if (fromAutoScan) {
            stringResolver.get(R.string.msg_captured_auto_login)
        } else {
            stringResolver.get(R.string.msg_logging_in_spoken)
        }
        _uiState.update {
            it.copy(
                isLoggingIn = true,
                statusText = stringResolver.get(R.string.msg_logging_in_visual, clean),
                statusSeverity = UiStatusSeverity.INFO
            )
        }
        announceFeedback(
            spokenMessage = startAnnouncement,
            priority = SpeechPriority.CRITICAL_FLUSH,
            delayMs = if (fromAutoScan) 220L else 0L
        )

        val gatewayIp = state.settings.gatewayIp
        loginJob = viewModelScope.launch {
            try {
                val result = authClient.login(clean, gatewayIp)
                if (result.success) {
                    feedback.playSuccessChord()
                    feedback.vibrateSuccess()
                } else {
                    feedback.playErrorTone()
                    feedback.vibrateError()
                }

                _uiState.update {
                    it.copy(
                        isLoggingIn = false,
                        statusText = result.message,
                        statusSeverity = if (result.success) UiStatusSeverity.SUCCESS else UiStatusSeverity.ERROR
                    )
                }

                if (result.success) {
                    announceFeedback(
                        spokenMessage = result.spokenMessage,
                        priority = SpeechPriority.CRITICAL_FLUSH,
                        delayMs = 430L
                    )
                    try {
                        preferencesRepository.addVoucherToHistory(clean)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Non-fatal storage error: hotspot login already succeeded.
                    }
                } else {
                    announceFeedback(
                        spokenMessage = result.spokenMessage,
                        priority = SpeechPriority.CRITICAL_FLUSH,
                        delayMs = 390L
                    )
                }
            } catch (_: CancellationException) {
                val cancelledMsg = stringResolver.get(R.string.msg_login_cancelled)
                _uiState.update {
                    it.copy(
                        isLoggingIn = false,
                        statusText = cancelledMsg,
                        statusSeverity = UiStatusSeverity.INFO
                    )
                }
                announceFeedback(cancelledMsg, priority = SpeechPriority.CRITICAL_FLUSH)
            } catch (_: Exception) {
                val failedMsg = stringResolver.get(R.string.msg_login_failed_generic)
                feedback.playErrorTone()
                feedback.vibrateError()
                _uiState.update {
                    it.copy(
                        isLoggingIn = false,
                        statusText = failedMsg,
                        statusSeverity = UiStatusSeverity.ERROR
                    )
                }
                announceFeedback(
                    spokenMessage = failedMsg,
                    priority = SpeechPriority.CRITICAL_FLUSH,
                    delayMs = 390L
                )
            }
        }
    }

    fun cancelLogin() {
        if (_uiState.value.isLoggingIn) {
            loginJob?.cancel()
            loginJob = null
        }
    }

    fun reLoginFromHistory(pin: String) {
        if (_uiState.value.isLoggingIn) {
            loginJob?.cancel()
            loginJob = null
            _uiState.update { it.copy(isLoggingIn = false) }
        }
        _uiState.update {
            it.copy(
                pinText = pin,
                currentTab = AppTab.SCAN
            )
        }
        executeLogin(pin)
    }

    fun clearHistory() {
        viewModelScope.launch {
            preferencesRepository.clearHistory()
        }
    }

    fun onCopySuccess() {
        _uiState.update {
            it.copy(
                statusText = stringResolver.get(R.string.msg_copied_status),
                statusSeverity = UiStatusSeverity.SUCCESS
            )
        }
        announceFeedback(
            spokenMessage = stringResolver.get(R.string.msg_copied_short),
            priority = SpeechPriority.CRITICAL_FLUSH
        )
    }

    fun handleBackPress(): Boolean {
        val state = _uiState.value
        return when {
            state.destination == AppDestination.About -> {
                closeAbout()
                true
            }

            state.destination == AppDestination.Welcome && !state.settings.isFirstLaunch -> {
                _uiState.update { it.copy(destination = AppDestination.Main) }
                true
            }

            state.isScanning -> {
                stopScanning()
                true
            }

            state.destination == AppDestination.Main && state.currentTab != AppTab.SCAN -> {
                selectTab(AppTab.SCAN)
                true
            }

            else -> false
        }
    }

    fun announceFeedback(
        spokenMessage: String,
        priority: SpeechPriority = SpeechPriority.CRITICAL_FLUSH,
        delayMs: Long = 0L
    ) {
        val settings = _uiState.value.settings
        feedback.speak(
            text = spokenMessage,
            enabled = settings.voiceAnnounce,
            voiceName = settings.selectedVoiceName,
            priority = priority,
            delayMs = delayMs
        )
    }

    private fun updateCameraStatusAndAnnounce(
        message: String,
        priority: SpeechPriority,
        delayMs: Long = 0L
    ) {
        _uiState.update { it.copy(cameraOverlayStatus = message) }
        announceFeedback(message, priority = priority, delayMs = delayMs)
    }

    override fun onCleared() {
        super.onCleared()
        loginJob?.cancel()
        feedback.release()
    }

    companion object {
        fun provideFactory(container: AppContainer): ViewModelProvider.Factory {
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(MainViewModel::class.java)) {
                        "Unknown ViewModel class: ${modelClass.name}"
                    }
                    return MainViewModel(
                        preferencesRepository = container.preferencesRepository,
                        authClient = container.authClient,
                        feedbackFactory = container::createFeedbackController,
                        stringResolver = container.stringResolver
                    ) as T
                }
            }
        }
    }
}

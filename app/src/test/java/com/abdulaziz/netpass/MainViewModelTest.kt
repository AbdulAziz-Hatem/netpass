package com.abdulaziz.netpass

import com.abdulaziz.netpass.camera.MoveDirection
import com.abdulaziz.netpass.camera.RadarLevel
import com.abdulaziz.netpass.camera.ScanGuidanceEvent
import com.abdulaziz.netpass.data.local.PreferencesRepository
import com.abdulaziz.netpass.domain.StringResolver
import com.abdulaziz.netpass.domain.VoucherValidator
import com.abdulaziz.netpass.feedback.FeedbackController
import com.abdulaziz.netpass.feedback.PcmTonePlayer
import com.abdulaziz.netpass.feedback.SpeechPriority
import com.abdulaziz.netpass.feedback.TtsEngineItem
import com.abdulaziz.netpass.feedback.TtsVoiceItem
import com.abdulaziz.netpass.model.AppSettings
import com.abdulaziz.netpass.model.AppTab
import com.abdulaziz.netpass.model.UiStatusSeverity
import com.abdulaziz.netpass.model.VoucherRecord
import com.abdulaziz.netpass.network.HotspotAuthClient
import com.abdulaziz.netpass.network.LoginResult
import com.abdulaziz.netpass.ui.AppDestination
import com.abdulaziz.netpass.ui.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private val testStrings = object : StringResolver {
        override fun get(resId: Int, vararg formatArgs: Any): String {
            return when (resId) {
                R.string.msg_camera_started -> "CAMERA_STARTED"
                R.string.msg_guide_card_detected -> "CENTERED_HOLD_STEADY"
                R.string.msg_guide_hold_still -> "HOLD_STILL"
                R.string.msg_dir_left -> "DIR_LEFT"
                R.string.msg_dir_right -> "DIR_RIGHT"
                R.string.msg_dir_closer -> "DIR_CLOSER"
                R.string.msg_dir_farther -> "DIR_FARTHER"
                R.string.msg_guide_blank_back -> "BLANK_CARD_BACK"
                R.string.msg_low_light_torch_on -> "LOW_LIGHT_TORCH_ON"
                R.string.msg_idle_timeout -> "IDLE_TIMEOUT"
                R.string.msg_captured_auto_login -> "CAPTURED_AUTO_LOGIN"
                R.string.msg_captured_manual_visual -> "CAPTURED:${formatArgs.firstOrNull()}"
                R.string.msg_captured_manual_spoken -> "CAPTURED_SPOKEN:${formatArgs.firstOrNull()}"
                R.string.msg_logging_in_visual -> "LOGGING_IN:${formatArgs.firstOrNull()}"
                R.string.msg_logging_in_spoken -> "LOGGING_IN_SPOKEN"
                R.string.msg_login_cancelled -> "LOGIN_CANCELLED"
                R.string.msg_pin_incomplete -> "PIN_TOO_SHORT:${formatArgs.firstOrNull()}"
                else -> "RES_$resId"
            }
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun init_setsInitializedAndRoutesToWelcomeWhenFirstLaunch() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = true))
        val auth = FakeHotspotAuthClient(activeGateway = "192.168.88.1")
        val feedback = FakeFeedbackController()

        val vm = MainViewModel(repo, auth, { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.isInitialized)
        assertEquals(AppDestination.Welcome, vm.uiState.value.destination)
        assertEquals("192.168.88.1", vm.uiState.value.activeWifiGateway)
        assertEquals("", vm.uiState.value.settings.gatewayIp)
    }

    @Test
    fun toggleDarkTheme_updatesPersistedSettingsAndUiState() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false, isDarkTheme = true))
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { FakeFeedbackController() }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.toggleDarkTheme()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.settings.isDarkTheme)
    }

    @Test
    fun resetDefaults_preservesIsFirstLaunchFalseAndEmptyAutoGateway() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(
            initialSettings = AppSettings(isFirstLaunch = false, gatewayIp = "login.net", isDarkTheme = false)
        )
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { FakeFeedbackController() }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.resetDefaults()
        advanceUntilIdle()

        assertEquals("", vm.uiState.value.settings.gatewayIp)
        assertTrue(vm.uiState.value.settings.isDarkTheme)
        assertFalse(vm.uiState.value.settings.isFirstLaunch)
    }

    @Test
    fun startScanning_defaultsTorchOffAndLowLightEnablesUnlessManuallyTurnedOff() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.startScanning()
        assertTrue(vm.uiState.value.isScanning)
        assertFalse(vm.uiState.value.torchEnabled)

        vm.onLowLightDetected()
        assertTrue(vm.uiState.value.torchEnabled)

        // Manual turn-off prevents automatic torch re-enable during the same scan
        vm.toggleTorch()
        assertFalse(vm.uiState.value.torchEnabled)
        vm.onLowLightDetected()
        assertFalse(vm.uiState.value.torchEnabled)
    }

    @Test
    fun onGuidanceEvent_holdStillPlaysCueAndVibratesWithLockInterrupt() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.startScanning()
        vm.onGuidanceEvent(ScanGuidanceEvent.HoldStillLocking)

        assertEquals(1, feedback.holdStillCueCount)
        assertEquals(1, feedback.vibrateHoldStillCount)
        assertEquals("HOLD_STILL", vm.uiState.value.cameraOverlayStatus)
        assertEquals(SpeechPriority.LOCK_INTERRUPT, feedback.lastSpokenPriority)
    }

    @Test
    fun init_defaultsZoomToOneAndToggleZoomSwitchesBetweenNormalAndMacro() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        assertEquals(1.0f, vm.uiState.value.currentZoom, 0.001f)

        vm.toggleZoom()
        assertEquals(2.0f, vm.uiState.value.currentZoom, 0.001f)

        vm.toggleZoom()
        assertEquals(1.0f, vm.uiState.value.currentZoom, 0.001f)
    }

    @Test
    fun onGuidanceEvent_blankCardBackHintUpdatesOverlayAndSpeaksDirectionalReplace() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.startScanning()
        vm.onGuidanceEvent(ScanGuidanceEvent.BlankCardBackHint)

        assertEquals("BLANK_CARD_BACK", vm.uiState.value.cameraOverlayStatus)
        assertEquals("BLANK_CARD_BACK", feedback.spokenMessages.last())
        assertEquals(SpeechPriority.DIRECTIONAL_REPLACE, feedback.lastSpokenPriority)
    }

    @Test
    fun onPinDetected_withAutoLoginExecutesOnceAndSavesHistoryOnSuccess() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false, autoLoginOnScan = true))
        val auth = FakeHotspotAuthClient(nextLoginResult = LoginResult(true, "تم الدخول بنجاح", "تم الدخول بنجاح"))
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, auth, { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.startScanning()
        vm.onPinDetected("98451236")
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isScanning)
        assertFalse(vm.uiState.value.torchEnabled)
        assertEquals("98451236", vm.uiState.value.pinText)
        assertEquals(UiStatusSeverity.SUCCESS, vm.uiState.value.statusSeverity)
        assertEquals(1, auth.loginCalls.size)
        assertEquals(1, vm.uiState.value.history.size)
        assertEquals("98451236", vm.uiState.value.history.first().pin)
        assertEquals(1, feedback.captureShutterCount)
        assertEquals(1, feedback.vibrateFoundCount)
        assertEquals(1, feedback.successChordCount)
    }

    @Test
    fun onPinDetected_manualModeSpeaksDigitByDigitPin() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false, autoLoginOnScan = false))
        val auth = FakeHotspotAuthClient()
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, auth, { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.startScanning()
        vm.onPinDetected("4012")
        advanceUntilIdle()

        assertTrue(auth.loginCalls.isEmpty())
        assertEquals("CAPTURED:4012", vm.uiState.value.statusText)
        assertTrue(feedback.spokenMessages.last().contains("4"))
        assertTrue(feedback.spokenMessages.last().contains("2"))
        assertFalse(feedback.spokenMessages.last().contains("4012"))
    }

    @Test
    fun cancelLogin_cancelsInFlightRequestAndResetsLoadingState() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val slowAuth = FakeHotspotAuthClient(delayMs = 5000L)
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, slowAuth, { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.executeLogin("12345678")
        advanceTimeBy(100L)
        assertTrue(vm.uiState.value.isLoggingIn)

        vm.cancelLogin()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isLoggingIn)
        assertEquals("LOGIN_CANCELLED", vm.uiState.value.statusText)
        assertEquals(UiStatusSeverity.INFO, vm.uiState.value.statusSeverity)
    }

    @Test
    fun voiceAnnounceDisabled_routesSpeakWithAppTtsFalseWithoutConflict() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false, voiceAnnounce = false))
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        assertFalse(feedback.ttsEnabledState!!)
        vm.startScanning()
        assertEquals(false, feedback.lastSpeakAppTtsEnabled)
    }

    @Test
    fun executeLogin_rejectsTooShortPinWithoutCallingAuthClient() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false, minLen = 6))
        val auth = FakeHotspotAuthClient()
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, auth, { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.executeLogin("1234")
        advanceUntilIdle()

        assertTrue(auth.loginCalls.isEmpty())
        assertEquals(UiStatusSeverity.ERROR, vm.uiState.value.statusSeverity)
        assertEquals(1, feedback.errorToneCount)
        assertEquals(1, feedback.vibrateErrorCount)
    }

    @Test
    fun onGuidanceEvent_cardDetectedWithDirectionSpeaksDirectCueWithoutCardLabel() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.startScanning()
        vm.onGuidanceEvent(ScanGuidanceEvent.CardDetected(MoveDirection.RIGHT))
        assertEquals("DIR_RIGHT", vm.uiState.value.cameraOverlayStatus)
        assertEquals("DIR_RIGHT", feedback.spokenMessages.last())

        vm.onGuidanceEvent(ScanGuidanceEvent.CardDetected(MoveDirection.LEFT))
        assertEquals("DIR_LEFT", vm.uiState.value.cameraOverlayStatus)
        assertEquals("DIR_LEFT", feedback.spokenMessages.last())

        vm.onGuidanceEvent(ScanGuidanceEvent.CardDetected(null))
        assertEquals("CENTERED_HOLD_STEADY", vm.uiState.value.cameraOverlayStatus)
    }

    @Test
    fun loginOutcome_delaysSpokenAnnouncementUntilAudioToneCompletes() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val failAuth = FakeHotspotAuthClient(nextLoginResult = LoginResult(false, "ERR", "ERR_SPOKEN"))
        val failFeedback = FakeFeedbackController()
        val failVm = MainViewModel(repo, failAuth, { failFeedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        failVm.executeLogin("12345678")
        advanceUntilIdle()
        assertEquals(1, failFeedback.errorToneCount)
        assertEquals(390L, failFeedback.lastSpeakDelayMs)

        val okAuth = FakeHotspotAuthClient(nextLoginResult = LoginResult(true, "OK", "OK_SPOKEN"))
        val okFeedback = FakeFeedbackController()
        val okVm = MainViewModel(repo, okAuth, { okFeedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        okVm.executeLogin("12345678")
        advanceUntilIdle()
        assertEquals(1, okFeedback.successChordCount)
        assertEquals(430L, okFeedback.lastSpeakDelayMs)
    }

    @Test
    fun pcmTonePlayer_encodeWav_writesValidLittleEndianPcmHeaderAndSamples() {
        val samples = shortArrayOf(0, 16384, -16384, 32767, -32768)
        val wav = PcmTonePlayer.encodeWav(samples, sampleRate = 44100)

        assertEquals(44 + samples.size * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        fun readLeInt(offset: Int): Int =
            (wav[offset].toInt() and 0xFF) or
                ((wav[offset + 1].toInt() and 0xFF) shl 8) or
                ((wav[offset + 2].toInt() and 0xFF) shl 16) or
                ((wav[offset + 3].toInt() and 0xFF) shl 24)

        fun readLeShort(offset: Int): Short =
            (((wav[offset + 1].toInt() and 0xFF) shl 8) or (wav[offset].toInt() and 0xFF)).toShort()

        assertEquals(36 + samples.size * 2, readLeInt(4))
        assertEquals(16, readLeInt(16))
        assertEquals(1.toShort(), readLeShort(20)) // PCM format
        assertEquals(1.toShort(), readLeShort(22)) // Mono
        assertEquals(44100, readLeInt(24))
        assertEquals(88200, readLeInt(28))
        assertEquals(2.toShort(), readLeShort(32))
        assertEquals(16.toShort(), readLeShort(34))
        assertEquals(samples.size * 2, readLeInt(40))

        for (i in samples.indices) {
            assertEquals(samples[i], readLeShort(44 + i * 2))
        }
    }

    @Test
    fun pcmTonePlayer_createToneWavBytes_generatesValidNonEmptyWavsForAllTones() {
        for (tone in PcmTonePlayer.Tone.entries) {
            val wav = PcmTonePlayer.createToneWavBytes(tone)
            assertTrue("Expected WAV bytes > 44 for ${tone.name}", wav.size > 44)
            assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        }
    }

    @Test
    fun pcmTonePlayer_selectPendingTone_doesNotStackRadarTicksOrOverwriteOutcomeTones() {
        // Radar ticks replace older radar ticks without queuing
        assertEquals(
            PcmTonePlayer.Tone.RADAR_NEAR,
            PcmTonePlayer.selectPendingTone(
                PcmTonePlayer.Tone.RADAR_IDLE,
                PcmTonePlayer.Tone.RADAR_NEAR
            )
        )
        // Outcome cues supersede queued radar ticks
        assertEquals(
            PcmTonePlayer.Tone.SUCCESS,
            PcmTonePlayer.selectPendingTone(
                PcmTonePlayer.Tone.RADAR_NEAR,
                PcmTonePlayer.Tone.SUCCESS
            )
        )
        // Lower-priority radar ticks never overwrite pending SUCCESS or ERROR
        assertEquals(
            PcmTonePlayer.Tone.SUCCESS,
            PcmTonePlayer.selectPendingTone(
                PcmTonePlayer.Tone.SUCCESS,
                PcmTonePlayer.Tone.RADAR_NEAR
            )
        )
        assertEquals(
            PcmTonePlayer.Tone.ERROR,
            PcmTonePlayer.selectPendingTone(
                PcmTonePlayer.Tone.ERROR,
                PcmTonePlayer.Tone.HOLD_STILL
            )
        )
        // Equal-priority newer outcome tone supersedes older one
        assertEquals(
            PcmTonePlayer.Tone.ERROR,
            PcmTonePlayer.selectPendingTone(
                PcmTonePlayer.Tone.SUCCESS,
                PcmTonePlayer.Tone.ERROR
            )
        )
    }

    @Test
    fun executeLogin_unexpectedExceptionPlaysErrorToneAndStopsLoading() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val throwingAuth = object : HotspotAuthClient {
            override fun isWifiConnected(): Boolean = true
            override fun isVpnActive(): Boolean = false
            override fun getActiveGatewayIp(): String = "192.168.88.1"
            override suspend fun login(pin: String, customGateway: String): LoginResult {
                throw IllegalStateException("Unexpected transport failure")
            }
        }
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, throwingAuth, { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.executeLogin("12345678")
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isLoggingIn)
        assertEquals(UiStatusSeverity.ERROR, vm.uiState.value.statusSeverity)
        assertEquals(1, feedback.errorToneCount)
        assertEquals(390L, feedback.lastSpeakDelayMs)
    }

    @Test
    fun handleBackPress_navigatesAboutThenScanningThenNonScanTab() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { FakeFeedbackController() }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.selectTab(AppTab.SETTINGS)
        vm.openAbout()
        assertEquals(AppDestination.About, vm.uiState.value.destination)

        assertTrue(vm.handleBackPress())
        assertEquals(AppDestination.Main, vm.uiState.value.destination)
        assertEquals(AppTab.SETTINGS, vm.uiState.value.currentTab)

        assertTrue(vm.handleBackPress())
        assertEquals(AppTab.SCAN, vm.uiState.value.currentTab)

        vm.startScanning()
        assertTrue(vm.handleBackPress())
        assertFalse(vm.uiState.value.isScanning)

        assertFalse(vm.handleBackPress())
    }

    @Test
    fun selectTtsVoiceAndEngine_announceWithUpdatedVoiceImmediatelyBeforeAsyncCollect() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(
            initialSettings = AppSettings(
                isFirstLaunch = false,
                selectedTtsEngine = "com.example.old",
                selectedVoiceName = "old-voice"
            )
        )
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.selectTtsVoice("new-voice", "New Voice")
        assertEquals("new-voice", feedback.lastSpokenVoiceName)
        assertEquals("new-voice", vm.uiState.value.settings.selectedVoiceName)

        vm.selectTtsEngine("com.example.new", "New Engine")
        assertEquals("", feedback.lastSpokenVoiceName)
        assertEquals("com.example.new", vm.uiState.value.settings.selectedTtsEngine)
        assertEquals("", vm.uiState.value.settings.selectedVoiceName)
        advanceUntilIdle()
    }

    @Test
    fun executeLogin_ignoresNonFatalHistoryStorageIoExceptionAfterSuccess() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false)).apply {
            historyWriteException = java.io.IOException("Disk full")
        }
        val auth = FakeHotspotAuthClient(nextLoginResult = LoginResult(true, "OK", "OK_SPOKEN"))
        val vm = MainViewModel(repo, auth, { FakeFeedbackController() }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.executeLogin("12345678")
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isLoggingIn)
        assertEquals(UiStatusSeverity.SUCCESS, vm.uiState.value.statusSeverity)
        assertEquals("OK", vm.uiState.value.statusText)
    }

    @Test
    fun replayedOnboardingBack_returnsToMain_andStopScanningResetsZoom() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { FakeFeedbackController() }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.startScanning()
        vm.toggleZoom()
        assertEquals(2.0f, vm.uiState.value.currentZoom)
        vm.stopScanning()
        assertEquals(1.0f, vm.uiState.value.currentZoom)

        vm.openOnboarding()
        assertEquals(AppDestination.Welcome, vm.uiState.value.destination)
        assertTrue(vm.uiState.value.canHandleBack)
        assertTrue(vm.handleBackPress())
        assertEquals(AppDestination.Main, vm.uiState.value.destination)
    }

    @Test
    fun reLoginFromHistory_cancelsInFlightLoginAndStartsNewLogin() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val auth = FakeHotspotAuthClient(delayMs = 500L, nextLoginResult = LoginResult(true, "OK", "OK_SPOKEN"))
        val vm = MainViewModel(repo, auth, { FakeFeedbackController() }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.executeLogin("11112222")
        advanceTimeBy(100)
        assertTrue(vm.uiState.value.isLoggingIn)

        vm.reLoginFromHistory("99998888")
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isLoggingIn)
        assertEquals("99998888", vm.uiState.value.pinText)
        assertEquals(listOf("99998888" to ""), auth.loginCalls)
    }

    @Test
    fun idleTimeout_entersAutoSleepWithSingleAnnouncementAndResumesCleanly() = runTest(testDispatcher) {
        val repo = FakePreferencesRepository(initialSettings = AppSettings(isFirstLaunch = false))
        val feedback = FakeFeedbackController()
        val vm = MainViewModel(repo, FakeHotspotAuthClient(), { feedback }, testStrings, testDispatcher)
        advanceUntilIdle()

        vm.startScanning()
        vm.onLowLightDetected()
        assertTrue(vm.uiState.value.torchEnabled)
        feedback.spokenMessages.clear()

        vm.onGuidanceEvent(ScanGuidanceEvent.IdleTimeout)

        val sleepState = vm.uiState.value
        assertTrue(sleepState.isScanning)
        assertTrue(sleepState.isCameraSleeping)
        assertFalse(sleepState.torchEnabled)
        assertEquals(RadarLevel.IDLE, sleepState.radarLevel)
        assertEquals("", sleepState.cameraOverlayStatus)
        assertEquals(1, feedback.captureShutterCount)
        assertEquals(1, feedback.spokenMessages.size)

        // Duplicate IdleTimeout while sleeping does not emit duplicate announcement
        vm.onGuidanceEvent(ScanGuidanceEvent.IdleTimeout)
        assertEquals(1, feedback.spokenMessages.size)

        // Resuming restores active scan session and bumps interaction trigger
        val beforeInteraction = sleepState.userInteractionCounter
        vm.resumeScanningFromSleep()
        val resumedState = vm.uiState.value
        assertTrue(resumedState.isScanning)
        assertFalse(resumedState.isCameraSleeping)
        assertTrue(resumedState.userInteractionCounter > beforeInteraction)
        assertEquals(2, feedback.spokenMessages.size)
    }

    private class FakePreferencesRepository(
        initialSettings: AppSettings = AppSettings(),
        initialHistory: List<VoucherRecord> = emptyList()
    ) : PreferencesRepository {

        var historyWriteException: Exception? = null

        private val _settings = MutableStateFlow(initialSettings)
        private val _history = MutableStateFlow(initialHistory)

        override val settingsFlow: Flow<AppSettings> = _settings
        override val historyFlow: Flow<List<VoucherRecord>> = _history

        override suspend fun saveSettings(settings: AppSettings) {
            val (min, max) = VoucherValidator.normalizeBounds(settings.minLen, settings.maxLen)
            _settings.value = settings.copy(minLen = min, maxLen = max)
        }

        override suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
            saveSettings(transform(_settings.value))
        }

        override suspend fun resetDefaults() {
            saveSettings(AppSettings(isFirstLaunch = false))
        }

        override suspend fun markOnboardingCompleted() {
            _settings.update { it.copy(isFirstLaunch = false) }
        }

        override suspend fun addVoucherToHistory(pin: String, timestamp: Long) {
            historyWriteException?.let { throw it }
            _history.update { current ->
                listOf(VoucherRecord(pin, timestamp)) + current.filter { it.pin != pin }
            }
        }

        override suspend fun clearHistory() {
            _history.value = emptyList()
        }
    }

    private class FakeHotspotAuthClient(
        private val activeGateway: String = "10.0.0.1",
        private val nextLoginResult: LoginResult = LoginResult(true, "OK"),
        private val delayMs: Long = 0L
    ) : HotspotAuthClient {

        val loginCalls = mutableListOf<Pair<String, String>>()

        override fun isWifiConnected(): Boolean = true
        override fun isVpnActive(): Boolean = false
        override fun getActiveGatewayIp(): String = activeGateway

        override suspend fun login(pin: String, customGateway: String): LoginResult {
            if (delayMs > 0) delay(delayMs)
            loginCalls.add(pin to customGateway)
            return nextLoginResult
        }
    }

    private class FakeFeedbackController : FeedbackController {
        var successChordCount = 0
        var errorToneCount = 0
        var radarTickCount = 0
        var holdStillCueCount = 0
        var captureShutterCount = 0
        var vibrateSuccessCount = 0
        var vibrateErrorCount = 0
        var vibrateFoundCount = 0
        var vibrateHoldStillCount = 0
        var ttsEnabledState: Boolean? = null
        var lastSpeakAppTtsEnabled: Boolean? = null
        var lastSpokenVoiceName: String? = null
        var lastSpokenPriority: SpeechPriority? = null
        var lastSpeakDelayMs: Long? = null
        var released = false
        val spokenMessages = mutableListOf<String>()

        override val availableVoicesFlow: StateFlow<List<TtsVoiceItem>> = MutableStateFlow(emptyList())

        override fun setEngine(pkg: String) {}
        override fun setTtsEnabled(enabled: Boolean) { ttsEnabledState = enabled }
        override fun registerScreenReaderAnnouncer(announcer: (String) -> Unit) {}
        override fun unregisterScreenReaderAnnouncer(announcer: (String) -> Unit) {}
        override fun getInstalledEngines(): List<TtsEngineItem> = emptyList()
        override fun getAvailableVoices(): List<TtsVoiceItem> = emptyList()
        override fun speak(
            text: String,
            enabled: Boolean,
            voiceName: String,
            priority: SpeechPriority,
            delayMs: Long
        ) {
            lastSpeakAppTtsEnabled = enabled
            lastSpokenVoiceName = voiceName
            lastSpokenPriority = priority
            lastSpeakDelayMs = delayMs
            spokenMessages.add(text)
        }
        override fun showToast(message: String) {}
        override fun playSuccessChord() { successChordCount++ }
        override fun playErrorTone() { errorToneCount++ }
        override fun playRadarTick(level: RadarLevel) { radarTickCount++ }
        override fun playHoldStillCue() { holdStillCueCount++ }
        override fun playCaptureShutter() { captureShutterCount++ }
        override fun vibrateSuccess() { vibrateSuccessCount++ }
        override fun vibrateError() { vibrateErrorCount++ }
        override fun vibrateFound() { vibrateFoundCount++ }
        override fun vibrateHoldStill() { vibrateHoldStillCount++ }
        override fun release() { released = true }
    }
}

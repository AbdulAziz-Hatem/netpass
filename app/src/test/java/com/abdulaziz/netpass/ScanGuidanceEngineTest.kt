package com.abdulaziz.netpass

import com.abdulaziz.netpass.camera.BoundingBox
import com.abdulaziz.netpass.camera.CandidateObservation
import com.abdulaziz.netpass.camera.CroppedRoiNv21
import com.abdulaziz.netpass.camera.FrameAnalysisInput
import com.abdulaziz.netpass.camera.LumaDeltaGate
import com.abdulaziz.netpass.camera.MoveDirection
import com.abdulaziz.netpass.camera.RadarLevel
import com.abdulaziz.netpass.camera.RoiCropper
import com.abdulaziz.netpass.camera.ScanGuidanceEngine
import com.abdulaziz.netpass.camera.ScanGuidanceEvent
import com.abdulaziz.netpass.domain.CardBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanGuidanceEngineTest {

    private val width = 1000
    private val height = 1000
    private val centeredBox = BoundingBox(left = 350, top = 450, right = 650, bottom = 520)

    @Test
    fun directionalGuidance_leftAndRightMatchBackCameraPhysics() {
        val engine = ScanGuidanceEngine()

        // Card on left side (centerX = 150 < 280): camera must move LEFT
        val leftBox = BoundingBox(left = 50, top = 450, right = 250, bottom = 520)
        val leftDecision = engine.onFrame(
            FrameAnalysisInput(
                nowMs = 1000L,
                frameWidth = width,
                frameHeight = height,
                hasAnyText = true,
                averageLuma = 120,
                bestCandidate = null,
                fallbackAnchorBox = leftBox
            )
        )
        assertEquals(ScanGuidanceEvent.CardDetected(MoveDirection.LEFT), leftDecision.guidanceEvent)

        // Card moves to right side (centerX = 850 > 720): camera must move RIGHT
        val rightBox = BoundingBox(left = 750, top = 450, right = 950, bottom = 520)
        val rightDecision = engine.onFrame(
            FrameAnalysisInput(
                nowMs = 2000L,
                frameWidth = width,
                frameHeight = height,
                hasAnyText = true,
                averageLuma = 120,
                bestCandidate = null,
                fallbackAnchorBox = rightBox
            )
        )
        assertEquals(ScanGuidanceEvent.Aligning(MoveDirection.RIGHT), rightDecision.guidanceEvent)
    }

    @Test
    fun directionalGuidance_reportsCloserFartherForwardBackward() {
        val engine = ScanGuidanceEngine()
        val tinyBox = BoundingBox(left = 480, top = 495, right = 520, bottom = 505)
        val d1 = engine.onFrame(
            FrameAnalysisInput(1000L, width, height, true, 120, null, tinyBox)
        )
        assertEquals(ScanGuidanceEvent.CardDetected(MoveDirection.CLOSER), d1.guidanceEvent)

        val wideBox = BoundingBox(left = 20, top = 450, right = 980, bottom = 520)
        val d2 = engine.onFrame(
            FrameAnalysisInput(2000L, width, height, true, 120, null, wideBox)
        )
        assertEquals(ScanGuidanceEvent.Aligning(MoveDirection.FARTHER), d2.guidanceEvent)

        val topBox = BoundingBox(left = 350, top = 80, right = 650, bottom = 150)
        val d3 = engine.onFrame(
            FrameAnalysisInput(3000L, width, height, true, 120, null, topBox)
        )
        assertEquals(ScanGuidanceEvent.Aligning(MoveDirection.FORWARD), d3.guidanceEvent)

        val bottomBox = BoundingBox(left = 350, top = 820, right = 650, bottom = 900)
        val d4 = engine.onFrame(
            FrameAnalysisInput(4000L, width, height, true, 120, null, bottomBox)
        )
        assertEquals(ScanGuidanceEvent.Aligning(MoveDirection.BACKWARD), d4.guidanceEvent)
    }

    @Test
    fun holdStillAndMajorityVote_emitsHoldStillBeforeConfirmingStablePin() {
        val engine = ScanGuidanceEngine()
        val cand = CandidateObservation("40125819", centeredBox, 200)

        // Frame 1: candidate appears -> must emit HoldStillLocking, must NOT capture yet
        val f1 = engine.onFrame(
            FrameAnalysisInput(1000L, width, height, true, 120, cand, centeredBox)
        )
        assertNull(f1.capturedPin)
        assertEquals(ScanGuidanceEvent.HoldStillLocking, f1.guidanceEvent)
        assertEquals(RadarLevel.LOCKING, f1.radarLevel)

        // Frame 2: moving sharply (deltaX = 120 > 35) -> must NOT capture while shaking
        val movedCand = CandidateObservation("40125819", BoundingBox(470, 450, 770, 520), 200)
        val f2 = engine.onFrame(
            FrameAnalysisInput(1120L, width, height, true, 120, movedCand, movedCand.box)
        )
        assertNull(f2.capturedPin)

        // Frame 3: steady at new position (stableCount = 1, matchCount = 3)
        val f3 = engine.onFrame(
            FrameAnalysisInput(1240L, width, height, true, 120, movedCand, movedCand.box)
        )
        assertNull(f3.capturedPin)

        // Frame 4: steady again (stableCount = 2, matchCount = 4 >= 3) -> confirmed capture!
        val f4 = engine.onFrame(
            FrameAnalysisInput(1360L, width, height, true, 120, movedCand, movedCand.box)
        )
        assertEquals("40125819", f4.capturedPin)
    }

    @Test
    fun adaptiveFpsAndIdleTimeout_startsInIdleAndTimesOutAt45s() {
        val engine = ScanGuidanceEngine()

        val start = engine.onFrame(
            FrameAnalysisInput(1000L, width, height, false, 120, null, null)
        )
        assertEquals(ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS, start.nextMinFrameIntervalMs)
        assertFalse(start.shouldPauseForIdleTimeout)

        // At 3s empty -> stays in IDLE_FRAME_INTERVAL_MS and emits SearchingIdle once
        val idle = engine.onFrame(
            FrameAnalysisInput(4000L, width, height, false, 120, null, null)
        )
        assertEquals(ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS, idle.nextMinFrameIntervalMs)
        assertEquals(ScanGuidanceEvent.SearchingIdle, idle.guidanceEvent)

        // Before 45s empty -> must NOT time out
        val beforeTimeout = engine.onFrame(
            FrameAnalysisInput(45_000L, width, height, false, 120, null, null)
        )
        assertFalse(beforeTimeout.shouldPauseForIdleTimeout)

        // At >= 45s empty -> emits IdleTimeout for Auto-Sleep
        val timeout = engine.onFrame(
            FrameAnalysisInput(46_500L, width, height, false, 120, null, null)
        )
        assertTrue(timeout.shouldPauseForIdleTimeout)
        assertEquals(ScanGuidanceEvent.IdleTimeout, timeout.guidanceEvent)
    }

    @Test
    fun initialPlacementPrompt_speaksOncePerSessionEvenAfterTextAppearsAndVanishes() {
        val engine = ScanGuidanceEngine()

        // First empty frame starts session timer; prompt fires once after EMPTY_FIRST_PROMPT_MS
        assertNull(
            engine.onFrame(FrameAnalysisInput(1000L, width, height, false, 120, null, null)).guidanceEvent
        )
        val firstPrompt = engine.onFrame(
            FrameAnalysisInput(3200L, width, height, false, 120, null, null)
        )
        assertEquals(ScanGuidanceEvent.SearchingIdle, firstPrompt.guidanceEvent)

        // Long empty stretch -> NEVER repeats SearchingIdle
        for (t in listOf(6000L, 12_000L, 20_000L, 30_000L, 40_000L)) {
            val frame = engine.onFrame(FrameAnalysisInput(t, width, height, false, 120, null, null))
            assertNotEquals(
                "SearchingIdle must not repeat at t=$t",
                ScanGuidanceEvent.SearchingIdle,
                frame.guidanceEvent
            )
        }

        // Transient text appears then disappears -> still must NOT repeat SearchingIdle in same session
        engine.onFrame(FrameAnalysisInput(41_000L, width, height, true, 120, null, centeredBox))
        val afterLost = engine.onFrame(FrameAnalysisInput(44_500L, width, height, false, 120, null, null))
        assertNotEquals(ScanGuidanceEvent.SearchingIdle, afterLost.guidanceEvent)

        // Manual resume / reset allows the initial prompt once in the new session
        engine.reset()
        assertNull(engine.onFrame(FrameAnalysisInput(1000L, width, height, false, 120, null, null)).guidanceEvent)
        val afterResumePrompt = engine.onFrame(
            FrameAnalysisInput(3200L, width, height, false, 120, null, null)
        )
        assertEquals(ScanGuidanceEvent.SearchingIdle, afterResumePrompt.guidanceEvent)
    }

    @Test
    fun idleTimeout_resetsDeadlineWhenTextDetectedOrUserInteracts() {
        val engine = ScanGuidanceEngine()
        assertFalse(
            engine.onFrame(FrameAnalysisInput(1000L, width, height, false, 120, null, null)).shouldPauseForIdleTimeout
        )

        // User interacts at 35s (e.g. toggles zoom/torch) -> resets 45s countdown to 80s
        engine.notifyUserInteraction(35_000L)
        assertFalse(
            engine.onFrame(FrameAnalysisInput(79_000L, width, height, false, 120, null, null)).shouldPauseForIdleTimeout
        )

        // Card text seen at 79_500ms -> resets 45s countdown again to 124_500ms
        engine.onFrame(FrameAnalysisInput(79_500L, width, height, true, 120, null, centeredBox))
        assertFalse(
            engine.onFrame(FrameAnalysisInput(123_000L, width, height, false, 120, null, null)).shouldPauseForIdleTimeout
        )

        val timeout = engine.onFrame(FrameAnalysisInput(125_000L, width, height, false, 120, null, null))
        assertTrue(timeout.shouldPauseForIdleTimeout)
        assertEquals(ScanGuidanceEvent.IdleTimeout, timeout.guidanceEvent)
    }

    @Test
    fun lumaDeltaGate_wakesOnSceneChangeAndReturnsToIdleAfterThreeEmptyFramesWithCooldown() {
        val gate = LumaDeltaGate()
        val baselineGrid = IntArray(LumaDeltaGate.GRID_SIZE) { 100 }
        val quietJitterGrid = IntArray(LumaDeltaGate.GRID_SIZE) { 103 }
        val cardPlacedGrid = IntArray(LumaDeltaGate.GRID_SIZE) { 145 }

        // Baseline frame -> stays idle (400ms / 2.5 FPS)
        assertFalse(gate.evaluatePreOcrMotion(baselineGrid, nowMs = 1000L))
        assertEquals(ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS, gate.onOcrOutcome(false, 1000L))

        // Small jitter below threshold -> stays idle
        assertFalse(gate.evaluatePreOcrMotion(quietJitterGrid, nowMs = 1400L))
        assertEquals(ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS, gate.onOcrOutcome(false, 1400L))

        // Card placed in front of camera (delta >= 14) -> wakes immediately to ACTIVE (110ms / ~9 FPS)
        assertTrue(gate.evaluatePreOcrMotion(cardPlacedGrid, nowMs = 1800L))
        // Empty frame #1 after wake -> stays fast
        assertEquals(ScanGuidanceEngine.ACTIVE_FRAME_INTERVAL_MS, gate.onOcrOutcome(false, 1800L))
        // Empty frame #2 after wake -> stays fast
        assertFalse(gate.evaluatePreOcrMotion(cardPlacedGrid, nowMs = 1910L))
        assertEquals(ScanGuidanceEngine.ACTIVE_FRAME_INTERVAL_MS, gate.onOcrOutcome(false, 1910L))
        // Empty frame #3 after wake -> drops back to IDLE (400ms) + activates cooldown
        assertFalse(gate.evaluatePreOcrMotion(cardPlacedGrid, nowMs = 2020L))
        assertEquals(ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS, gate.onOcrOutcome(false, 2020L))

        // Lighting flicker during cooldown (< 2020 + 1800ms) -> ignored
        val flickerGrid = IntArray(LumaDeltaGate.GRID_SIZE) { 190 }
        assertFalse(gate.evaluatePreOcrMotion(flickerGrid, nowMs = 2600L))
        assertEquals(ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS, gate.onOcrOutcome(false, 2600L))

        // After cooldown expires -> real change wakes cleanly again
        val secondCardGrid = IntArray(LumaDeltaGate.GRID_SIZE) { 120 }
        assertTrue(gate.evaluatePreOcrMotion(secondCardGrid, nowMs = 4000L))
        assertEquals(ScanGuidanceEngine.ACTIVE_FRAME_INTERVAL_MS, gate.onOcrOutcome(true, 4000L))
    }

    @Test
    fun lowLightDetection_triggersTorchAfterContinuousDarkFrames() {
        val engine = ScanGuidanceEngine()

        val f1 = engine.onFrame(FrameAnalysisInput(1000L, width, height, false, 30, null, null))
        assertFalse(f1.shouldTriggerLowLightTorch)

        val f2 = engine.onFrame(FrameAnalysisInput(2900L, width, height, false, 28, null, null))
        assertTrue(f2.shouldTriggerLowLightTorch)

        // Should only fire once per scan session
        val f3 = engine.onFrame(FrameAnalysisInput(4000L, width, height, false, 25, null, null))
        assertFalse(f3.shouldTriggerLowLightTorch)
    }

    @Test
    fun onDemandFocus_requestsFocusOnlyAfterProlongedUnreadableText() {
        val engine = ScanGuidanceEngine()

        val f1 = engine.onFrame(FrameAnalysisInput(1000L, width, height, true, 120, null, centeredBox))
        assertFalse(f1.shouldRequestOnDemandFocus)

        val f2 = engine.onFrame(FrameAnalysisInput(4600L, width, height, true, 120, null, centeredBox))
        assertTrue(f2.shouldRequestOnDemandFocus)
    }

    @Test
    fun instantCapture_returnsCandidateOrEmptyEvent() {
        val engine = ScanGuidanceEngine()
        val emptyCapture = engine.onFrame(
            FrameAnalysisInput(1000L, width, height, false, 120, null, null, isInstantCapture = true)
        )
        assertNull(emptyCapture.capturedPin)
        assertEquals(ScanGuidanceEvent.InstantCaptureEmpty, emptyCapture.guidanceEvent)

        val cand = CandidateObservation("87654321", centeredBox, 180)
        val successCapture = engine.onFrame(
            FrameAnalysisInput(1200L, width, height, true, 120, cand, centeredBox, isInstantCapture = true)
        )
        assertEquals("87654321", successCapture.capturedPin)
    }

    @Test
    fun blankCardBackHint_firesOnceForBrightEmptyFramesAndNotForNormalLuma() {
        val normalEngine = ScanGuidanceEngine()
        assertNull(
            normalEngine.onFrame(FrameAnalysisInput(1000L, width, height, false, 120, null, null)).guidanceEvent
        )
        assertEquals(
            ScanGuidanceEvent.SearchingIdle,
            normalEngine.onFrame(FrameAnalysisInput(4000L, width, height, false, 120, null, null)).guidanceEvent
        )
        assertNull(
            normalEngine.onFrame(FrameAnalysisInput(5500L, width, height, false, 120, null, null)).guidanceEvent
        )

        val brightEngine = ScanGuidanceEngine()
        val f1 = brightEngine.onFrame(
            FrameAnalysisInput(1000L, width, height, false, 175, null, null)
        )
        assertNull(f1.guidanceEvent)

        val f2 = brightEngine.onFrame(
            FrameAnalysisInput(3200L, width, height, false, 170, null, null)
        )
        assertEquals(ScanGuidanceEvent.SearchingIdle, f2.guidanceEvent)

        // >= 4200ms continuous bright featureless empty surface -> BlankCardBackHint fires once
        val f3 = brightEngine.onFrame(
            FrameAnalysisInput(5200L, width, height, false, 172, null, null)
        )
        assertEquals(ScanGuidanceEvent.BlankCardBackHint, f3.guidanceEvent)

        // Must NOT fire again within the same scan session
        val f4 = brightEngine.onFrame(
            FrameAnalysisInput(11_500L, width, height, false, 180, null, null)
        )
        assertNotEquals(ScanGuidanceEvent.BlankCardBackHint, f4.guidanceEvent)

        // reset() clears the one-shot hint flag
        brightEngine.reset()
        assertNull(
            brightEngine.onFrame(FrameAnalysisInput(1000L, width, height, false, 160, null, null)).guidanceEvent
        )
        assertEquals(
            ScanGuidanceEvent.BlankCardBackHint,
            brightEngine.onFrame(FrameAnalysisInput(5200L, width, height, false, 160, null, null)).guidanceEvent
        )
    }

    @Test
    fun blankCardBackHint_resetsContinuousTimerWhenTextAppears() {
        val engine = ScanGuidanceEngine()
        assertNull(
            engine.onFrame(FrameAnalysisInput(1000L, width, height, false, 170, null, null)).guidanceEvent
        )

        // Brief text frame resets the bright blank-surface streak
        engine.onFrame(FrameAnalysisInput(4000L, width, height, true, 170, null, centeredBox))

        // Only 0ms into new bright empty streak -> must not emit BlankCardBackHint yet
        val afterText = engine.onFrame(
            FrameAnalysisInput(5300L, width, height, false, 170, null, null)
        )
        assertNotEquals(ScanGuidanceEvent.BlankCardBackHint, afterText.guidanceEvent)

        // 4200ms after the new streak started -> now emits BlankCardBackHint
        val steadyBlank = engine.onFrame(
            FrameAnalysisInput(9500L, width, height, false, 170, null, null)
        )
        assertEquals(ScanGuidanceEvent.BlankCardBackHint, steadyBlank.guidanceEvent)
    }

    @Test
    fun consensusWindow_rejectsPrematureLockWhenLongerHigherScoringCandidateInWindow() {
        val engine = ScanGuidanceEngine()
        val longerHighScore = CandidateObservation("123456789012", centeredBox, 260)
        val shorterLowerScore = CandidateObservation("12345678", centeredBox, 200)

        // Frame 1: longer, higher-scoring candidate appears in recent window
        val f1 = engine.onFrame(
            FrameAnalysisInput(1000L, width, height, true, 120, longerHighScore, centeredBox)
        )
        assertNull(f1.capturedPin)

        // Frames 2..4: shorter lower-scoring truncation repeats steadily
        val f2 = engine.onFrame(
            FrameAnalysisInput(1120L, width, height, true, 120, shorterLowerScore, centeredBox)
        )
        assertNull(f2.capturedPin)

        val f3 = engine.onFrame(
            FrameAnalysisInput(1240L, width, height, true, 120, shorterLowerScore, centeredBox)
        )
        assertNull(f3.capturedPin)

        // Even at 3 matches & 3 steady frames, longer higher-scoring candidate in window blocks premature lock
        val f4 = engine.onFrame(
            FrameAnalysisInput(1360L, width, height, true, 120, shorterLowerScore, centeredBox)
        )
        assertNull(f4.capturedPin)

        // Frame 5: once Frame 1 slides out of the 4-frame window, consistent candidate can lock
        val f5 = engine.onFrame(
            FrameAnalysisInput(1480L, width, height, true, 120, shorterLowerScore, centeredBox)
        )
        assertEquals("12345678", f5.capturedPin)
    }

    @Test
    fun clippedHeroCandidate_steersUserInsteadOfLocking() {
        val engine = ScanGuidanceEngine()
        val leftClipped = BoundingBox(left = 4, top = 450, right = 580, bottom = 520)
        val f1 = engine.onFrame(
            FrameAnalysisInput(
                nowMs = 1000L,
                frameWidth = width,
                frameHeight = height,
                hasAnyText = true,
                averageLuma = 120,
                bestCandidate = null,
                fallbackAnchorBox = leftClipped,
                hasClippedHeroCandidate = true
            )
        )
        assertNull(f1.capturedPin)
        assertEquals(ScanGuidanceEvent.CardDetected(MoveDirection.LEFT), f1.guidanceEvent)
        assertEquals(RadarLevel.TRACKING_FAR, f1.radarLevel)

        val rightClipped = BoundingBox(left = 420, top = 450, right = 996, bottom = 520)
        val f2 = engine.onFrame(
            FrameAnalysisInput(
                nowMs = 2000L,
                frameWidth = width,
                frameHeight = height,
                hasAnyText = true,
                averageLuma = 120,
                bestCandidate = null,
                fallbackAnchorBox = rightClipped,
                hasClippedHeroCandidate = true
            )
        )
        assertNull(f2.capturedPin)
        assertEquals(ScanGuidanceEvent.Aligning(MoveDirection.RIGHT), f2.guidanceEvent)
    }

    @Test
    fun roiCropper_mapRoiBoxToFullUpright_reversesScaleAndOffsetAcrossAllRotations() {
        val sensorW = 1920
        val sensorH = 1080
        val scale = 1.5f

        for (rotation in listOf(0, 90, 180, 270)) {
            val isSwapped = rotation == 90 || rotation == 270
            val fullUprightW = if (isSwapped) sensorH else sensorW
            val fullUprightH = if (isSwapped) sensorW else sensorH

            val rawCrop = RoiCropper.computeSensorCropRect(
                sensorWidth = sensorW,
                sensorHeight = sensorH,
                rotationDegrees = rotation
            )
            assertNotNull("Sensor crop null for rotation=$rotation", rawCrop)
            val sensorCrop = requireNotNull(rawCrop)

            val cropW = sensorCrop.right - sensorCrop.left
            val cropH = sensorCrop.bottom - sensorCrop.top
            val outW = (cropW * scale).toInt()
            val outH = (cropH * scale).toInt()
            assertEquals("Even NV21 width for rotation=$rotation", 0, outW % 2)
            assertEquals("Even NV21 height for rotation=$rotation", 0, outH % 2)

            val crop = CroppedRoiNv21(
                nv21Bytes = ByteArray(0),
                width = outW,
                height = outH,
                sensorCropLeft = sensorCrop.left,
                sensorCropTop = sensorCrop.top,
                sensorCropWidth = cropW,
                sensorCropHeight = cropH,
                scaleFactor = scale
            )

            // Pick a target box strictly inside the upright crop area
            val cropUpright = RoiCropper.sensorBoxToUprightBox(sensorCrop, rotation, sensorW, sensorH)
            val expectedFullUpright = CardBox(
                left = cropUpright.left + 120,
                top = cropUpright.top + 80,
                right = cropUpright.left + 320,
                bottom = cropUpright.top + 120
            )
            val roiBox = CardBox(
                left = ((expectedFullUpright.left - cropUpright.left) * scale).toInt(),
                top = ((expectedFullUpright.top - cropUpright.top) * scale).toInt(),
                right = ((expectedFullUpright.right - cropUpright.left) * scale).toInt(),
                bottom = ((expectedFullUpright.bottom - cropUpright.top) * scale).toInt()
            )

            val mapped = RoiCropper.mapRoiBoxToFullUpright(
                roiBox = roiBox,
                crop = crop,
                rotationDegrees = rotation,
                fullUprightW = fullUprightW,
                fullUprightH = fullUprightH
            )
            assertEquals("Failed mapping for rotation=$rotation", expectedFullUpright, mapped)
        }
    }

    @Test
    fun roiCropper_upscaleAndStretchCroppedY_producesEvenNv21WithNeutralChroma() {
        val cropW = 100
        val cropH = 80
        val srcY = ByteArray(cropW * cropH) { idx ->
            (90 + (idx % 81)).toByte()
        }

        val rawResult = RoiCropper.upscaleAndStretchCroppedY(
            croppedY = srcY,
            sensorCropLeft = 20,
            sensorCropTop = 10,
            sensorCropWidth = cropW,
            sensorCropHeight = cropH,
            upscaleFactor = 1.5f
        )
        assertNotNull(rawResult)
        val result = requireNotNull(rawResult)

        assertEquals(150, result.width)
        assertEquals(120, result.height)
        assertEquals(0, result.width % 2)
        assertEquals(0, result.height % 2)

        val ySize = result.width * result.height
        assertEquals(ySize + ySize / 2, result.nv21Bytes.size)

        var minOut = 255
        var maxOut = 0
        for (i in 0 until ySize) {
            val v = result.nv21Bytes[i].toInt() and 0xFF
            if (v < minOut) minOut = v
            if (v > maxOut) maxOut = v
        }
        assertTrue("Expected stretched min < 90, got $minOut", minOut < 90)
        assertTrue("Expected stretched max > 170, got $maxOut", maxOut > 170)

        for (i in ySize until result.nv21Bytes.size) {
            assertEquals(0x80.toByte(), result.nv21Bytes[i])
        }
    }

    @Test
    fun briefEmptyBlurWhilePanning_doesNotResetTrackingOrEmitCardLost() {
        val engine = ScanGuidanceEngine()
        val leftBox = BoundingBox(left = 50, top = 450, right = 250, bottom = 520)

        // Frame 1: pan starts off-center
        val f1 = engine.onFrame(
            FrameAnalysisInput(1000L, width, height, true, 120, null, leftBox)
        )
        assertEquals(ScanGuidanceEvent.CardDetected(MoveDirection.LEFT), f1.guidanceEvent)

        // Frame 2: brief 120ms blur gap during panning -> must NOT emit CardLost or reset tracking
        val blur = engine.onFrame(
            FrameAnalysisInput(1120L, width, height, false, 120, null, null)
        )
        assertNull(blur.guidanceEvent)

        // Frame 3: text reappears off-center -> must NOT re-emit CardDetected
        val f3 = engine.onFrame(
            FrameAnalysisInput(1750L, width, height, true, 120, null, BoundingBox(750, 450, 950, 520))
        )
        assertEquals(ScanGuidanceEvent.Aligning(MoveDirection.RIGHT), f3.guidanceEvent)
    }

    @Test
    fun holdingCandidate_emitsCardLostOnlyAfterHysteresisElapsed() {
        val engine = ScanGuidanceEngine()
        val cand = CandidateObservation("40125819", centeredBox, 200)

        val f1 = engine.onFrame(
            FrameAnalysisInput(1000L, width, height, true, 120, cand, centeredBox)
        )
        assertEquals(ScanGuidanceEvent.HoldStillLocking, f1.guidanceEvent)

        // Brief empty frame (< 700ms hysteresis) -> does NOT announce CardLost
        val briefEmpty = engine.onFrame(
            FrameAnalysisInput(1200L, width, height, false, 120, null, null)
        )
        assertNull(briefEmpty.guidanceEvent)

        // Sustained empty (>= 700ms hysteresis) -> now emits CardLost once
        val lost = engine.onFrame(
            FrameAnalysisInput(1950L, width, height, false, 120, null, null)
        )
        assertEquals(ScanGuidanceEvent.CardLost, lost.guidanceEvent)
    }
}

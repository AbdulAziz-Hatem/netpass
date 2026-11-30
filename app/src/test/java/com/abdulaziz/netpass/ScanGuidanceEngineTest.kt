package com.abdulaziz.netpass

import com.abdulaziz.netpass.camera.BoundingBox
import com.abdulaziz.netpass.camera.CandidateObservation
import com.abdulaziz.netpass.camera.FrameAnalysisInput
import com.abdulaziz.netpass.camera.MoveDirection
import com.abdulaziz.netpass.camera.RadarLevel
import com.abdulaziz.netpass.camera.ScanGuidanceEngine
import com.abdulaziz.netpass.camera.ScanGuidanceEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun adaptiveFpsAndIdleTimeout_reducesFrameRateWhenEmptyAndTimesOutAt60s() {
        val engine = ScanGuidanceEngine()

        val start = engine.onFrame(
            FrameAnalysisInput(1000L, width, height, false, 120, null, null)
        )
        assertEquals(ScanGuidanceEngine.COOLDOWN_FRAME_INTERVAL_MS, start.nextMinFrameIntervalMs)
        assertFalse(start.shouldPauseForIdleTimeout)

        // After 3s empty -> drops to IDLE_FRAME_INTERVAL_MS (400ms / 2.5 FPS)
        val idle = engine.onFrame(
            FrameAnalysisInput(4000L, width, height, false, 120, null, null)
        )
        assertEquals(ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS, idle.nextMinFrameIntervalMs)
        assertEquals(ScanGuidanceEvent.SearchingIdle, idle.guidanceEvent)

        // After 60s empty -> emits IdleTimeout
        val timeout = engine.onFrame(
            FrameAnalysisInput(61_500L, width, height, false, 120, null, null)
        )
        assertTrue(timeout.shouldPauseForIdleTimeout)
        assertEquals(ScanGuidanceEvent.IdleTimeout, timeout.guidanceEvent)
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
}

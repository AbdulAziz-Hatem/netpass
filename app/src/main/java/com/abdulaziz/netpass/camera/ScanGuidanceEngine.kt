package com.abdulaziz.netpass.camera

import kotlin.math.abs

enum class MoveDirection {
    CLOSER,
    FARTHER,
    LEFT,
    RIGHT,
    FORWARD,
    BACKWARD
}

enum class RadarLevel {
    IDLE,
    TRACKING_FAR,
    TRACKING_NEAR,
    LOCKING
}

data class BoundingBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2
}

data class CandidateObservation(
    val pin: String,
    val box: BoundingBox,
    val score: Int
)

sealed interface ScanGuidanceEvent {
    data object SearchingIdle : ScanGuidanceEvent
    data class CardDetected(val direction: MoveDirection?) : ScanGuidanceEvent
    data class Aligning(val direction: MoveDirection) : ScanGuidanceEvent
    data object HoldStillLocking : ScanGuidanceEvent
    data object HoldStillNudge : ScanGuidanceEvent
    data object CardLost : ScanGuidanceEvent
    data object InstantCaptureEmpty : ScanGuidanceEvent
    data object IdleTimeout : ScanGuidanceEvent
}

data class FrameAnalysisInput(
    val nowMs: Long,
    val frameWidth: Int,
    val frameHeight: Int,
    val hasAnyText: Boolean,
    val averageLuma: Int?,
    val bestCandidate: CandidateObservation?,
    val fallbackAnchorBox: BoundingBox?,
    val isInstantCapture: Boolean = false
)

data class FrameDecision(
    val capturedPin: String? = null,
    val guidanceEvent: ScanGuidanceEvent? = null,
    val radarLevel: RadarLevel = RadarLevel.IDLE,
    val shouldTriggerLowLightTorch: Boolean = false,
    val shouldRequestOnDemandFocus: Boolean = false,
    val shouldPauseForIdleTimeout: Boolean = false,
    val nextMinFrameIntervalMs: Long = ScanGuidanceEngine.ACTIVE_FRAME_INTERVAL_MS
)

class ScanGuidanceEngine {

    private var initializedAtMs = 0L
    private var lastTextSeenAtMs = 0L
    private var lastGuidanceAtMs = 0L
    private var lastEmptyPromptAtMs = 0L
    private var lastHoldStillAtMs = 0L
    private var firstUnreadableTextAtMs = 0L
    private var lastFocusRequestedAtMs = 0L
    private var lowLightSinceMs = 0L

    private var hasPromptedEmpty = false
    private var wasTrackingCard = false
    private var wasHoldingCandidate = false
    private var lowLightTriggered = false

    private var lastSpokenDirection: MoveDirection? = null
    private var prevAnchorCenterX = -1
    private var prevAnchorCenterY = -1
    private var stableFrameCount = 0

    private val recentCandidates = ArrayDeque<String?>(CANDIDATE_WINDOW_SIZE)

    fun reset() {
        initializedAtMs = 0L
        lastTextSeenAtMs = 0L
        lastGuidanceAtMs = 0L
        lastEmptyPromptAtMs = 0L
        lastHoldStillAtMs = 0L
        firstUnreadableTextAtMs = 0L
        lastFocusRequestedAtMs = 0L
        lowLightSinceMs = 0L
        hasPromptedEmpty = false
        wasTrackingCard = false
        wasHoldingCandidate = false
        lowLightTriggered = false
        lastSpokenDirection = null
        prevAnchorCenterX = -1
        prevAnchorCenterY = -1
        stableFrameCount = 0
        recentCandidates.clear()
    }

    fun onFrame(input: FrameAnalysisInput): FrameDecision {
        if (initializedAtMs == 0L) {
            initializedAtMs = input.nowMs
            lastTextSeenAtMs = input.nowMs
        }

        if (input.isInstantCapture) {
            return if (input.bestCandidate != null) {
                FrameDecision(
                    capturedPin = input.bestCandidate.pin,
                    radarLevel = RadarLevel.LOCKING
                )
            } else {
                lastGuidanceAtMs = input.nowMs
                FrameDecision(
                    guidanceEvent = ScanGuidanceEvent.InstantCaptureEmpty,
                    radarLevel = if (input.hasAnyText) RadarLevel.TRACKING_FAR else RadarLevel.IDLE,
                    shouldRequestOnDemandFocus = input.hasAnyText
                )
            }
        }

        val lowLightTorch = evaluateLowLight(input.averageLuma, input.nowMs)

        if (!input.hasAnyText) {
            return handleEmptyFrame(input.nowMs, lowLightTorch)
        }

        lastTextSeenAtMs = input.nowMs
        hasPromptedEmpty = false

        val anchor = input.bestCandidate?.box ?: input.fallbackAnchorBox
            ?: return FrameDecision(
                radarLevel = RadarLevel.TRACKING_FAR,
                shouldTriggerLowLightTorch = lowLightTorch,
                nextMinFrameIntervalMs = ACTIVE_FRAME_INTERVAL_MS
            )

        val isSteady = updateStability(anchor, input.frameWidth, input.frameHeight)
        val isCenteredX = anchor.centerX in (input.frameWidth * 0.22).toInt()..(input.frameWidth * 0.78).toInt()
        val isCenteredY = anchor.centerY in (input.frameHeight * 0.20).toInt()..(input.frameHeight * 0.80).toInt()
        val isGoodScale = anchor.height >= 16 &&
            anchor.width in (input.frameWidth * 0.10).toInt()..(input.frameWidth * 0.92).toInt()
        val isSweetSpot = isCenteredX && isCenteredY && isGoodScale

        val direction = resolveDirection(anchor, input.frameWidth, input.frameHeight)

        pushCandidate(input.bestCandidate?.pin)

        if (input.bestCandidate != null) {
            firstUnreadableTextAtMs = 0L
            val pin = input.bestCandidate.pin
            val matchCount = recentCandidates.count { it == pin }
            val confirmed = (matchCount >= 3 && stableFrameCount >= 2) ||
                (isSweetSpot && matchCount >= 2 && stableFrameCount >= 3)

            if (confirmed) {
                return FrameDecision(
                    capturedPin = pin,
                    radarLevel = RadarLevel.LOCKING,
                    shouldTriggerLowLightTorch = lowLightTorch,
                    nextMinFrameIntervalMs = ACTIVE_FRAME_INTERVAL_MS
                )
            }

            val enteringHoldStill = !wasHoldingCandidate
            wasHoldingCandidate = true
            wasTrackingCard = true

            val event = when {
                enteringHoldStill -> {
                    lastHoldStillAtMs = input.nowMs
                    lastGuidanceAtMs = input.nowMs
                    ScanGuidanceEvent.HoldStillLocking
                }

                !isSteady && (input.nowMs - lastHoldStillAtMs >= HOLD_STILL_NUDGE_INTERVAL_MS) -> {
                    lastHoldStillAtMs = input.nowMs
                    lastGuidanceAtMs = input.nowMs
                    ScanGuidanceEvent.HoldStillNudge
                }

                (direction == MoveDirection.CLOSER || direction == MoveDirection.FARTHER) &&
                    (input.nowMs - lastHoldStillAtMs >= HOLD_STILL_NUDGE_INTERVAL_MS) &&
                    (input.nowMs - lastGuidanceAtMs >= DIRECTION_REPEAT_CADENCE_MS) -> {
                    lastGuidanceAtMs = input.nowMs
                    lastSpokenDirection = direction
                    ScanGuidanceEvent.Aligning(direction)
                }

                else -> null
            }

            return FrameDecision(
                guidanceEvent = event,
                radarLevel = RadarLevel.LOCKING,
                shouldTriggerLowLightTorch = lowLightTorch,
                nextMinFrameIntervalMs = ACTIVE_FRAME_INTERVAL_MS
            )
        }

        wasHoldingCandidate = false
        if (firstUnreadableTextAtMs == 0L) {
            firstUnreadableTextAtMs = input.nowMs
        }
        val shouldFocus = isSweetSpot &&
            (input.nowMs - firstUnreadableTextAtMs >= ON_DEMAND_FOCUS_DELAY_MS) &&
            (input.nowMs - lastFocusRequestedAtMs >= ON_DEMAND_FOCUS_COOLDOWN_MS)
        if (shouldFocus) {
            lastFocusRequestedAtMs = input.nowMs
        }

        val radarLevel = if (isSweetSpot) RadarLevel.TRACKING_NEAR else RadarLevel.TRACKING_FAR
        val event = resolveTrackingGuidance(direction, input.nowMs)

        return FrameDecision(
            guidanceEvent = event,
            radarLevel = radarLevel,
            shouldTriggerLowLightTorch = lowLightTorch,
            shouldRequestOnDemandFocus = shouldFocus,
            nextMinFrameIntervalMs = ACTIVE_FRAME_INTERVAL_MS
        )
    }

    private fun handleEmptyFrame(nowMs: Long, lowLightTorch: Boolean): FrameDecision {
        recentCandidates.clear()
        stableFrameCount = 0
        prevAnchorCenterX = -1
        prevAnchorCenterY = -1
        firstUnreadableTextAtMs = 0L

        val idleElapsed = nowMs - lastTextSeenAtMs
        val nextInterval = if (idleElapsed >= IDLE_FPS_THRESHOLD_MS) {
            IDLE_FRAME_INTERVAL_MS
        } else {
            COOLDOWN_FRAME_INTERVAL_MS
        }

        if (idleElapsed >= IDLE_TIMEOUT_MS) {
            return FrameDecision(
                guidanceEvent = ScanGuidanceEvent.IdleTimeout,
                radarLevel = RadarLevel.IDLE,
                shouldPauseForIdleTimeout = true,
                nextMinFrameIntervalMs = IDLE_FRAME_INTERVAL_MS
            )
        }

        val event = when {
            wasHoldingCandidate -> {
                wasHoldingCandidate = false
                wasTrackingCard = false
                if (nowMs - lastGuidanceAtMs >= 700L) {
                    lastGuidanceAtMs = nowMs
                    ScanGuidanceEvent.CardLost
                } else {
                    null
                }
            }

            else -> {
                wasTrackingCard = false
                val shouldPromptFirst = !hasPromptedEmpty && idleElapsed >= EMPTY_FIRST_PROMPT_MS
                val shouldRepeat = hasPromptedEmpty && (nowMs - lastEmptyPromptAtMs >= EMPTY_REPEAT_PROMPT_MS)
                if ((shouldPromptFirst || shouldRepeat) && (nowMs - lastGuidanceAtMs >= 1200L)) {
                    hasPromptedEmpty = true
                    lastEmptyPromptAtMs = nowMs
                    lastGuidanceAtMs = nowMs
                    ScanGuidanceEvent.SearchingIdle
                } else {
                    null
                }
            }
        }

        return FrameDecision(
            guidanceEvent = event,
            radarLevel = RadarLevel.IDLE,
            shouldTriggerLowLightTorch = lowLightTorch,
            nextMinFrameIntervalMs = nextInterval
        )
    }

    private fun evaluateLowLight(averageLuma: Int?, nowMs: Long): Boolean {
        if (lowLightTriggered || averageLuma == null) return false
        return if (averageLuma < LOW_LIGHT_LUMA_THRESHOLD) {
            if (lowLightSinceMs == 0L) {
                lowLightSinceMs = nowMs
                false
            } else if (nowMs - lowLightSinceMs >= LOW_LIGHT_HOLD_MS) {
                lowLightTriggered = true
                true
            } else {
                false
            }
        } else {
            lowLightSinceMs = 0L
            false
        }
    }

    private fun updateStability(anchor: BoundingBox, frameWidth: Int, frameHeight: Int): Boolean {
        val isSteady = prevAnchorCenterX >= 0 &&
            abs(anchor.centerX - prevAnchorCenterX) < (frameWidth * STABILITY_TOLERANCE_RATIO) &&
            abs(anchor.centerY - prevAnchorCenterY) < (frameHeight * STABILITY_TOLERANCE_RATIO)
        prevAnchorCenterX = anchor.centerX
        prevAnchorCenterY = anchor.centerY
        if (isSteady) {
            stableFrameCount++
        } else {
            stableFrameCount = 0
        }
        return isSteady
    }

    private fun resolveDirection(anchor: BoundingBox, frameWidth: Int, frameHeight: Int): MoveDirection? {
        return when {
            anchor.height < 16 || anchor.width < (frameWidth * 0.10) -> MoveDirection.CLOSER
            anchor.width > (frameWidth * 0.92) -> MoveDirection.FARTHER
            anchor.centerX < (frameWidth * 0.28) -> MoveDirection.LEFT
            anchor.centerX > (frameWidth * 0.72) -> MoveDirection.RIGHT
            anchor.centerY < (frameHeight * 0.25) -> MoveDirection.FORWARD
            anchor.centerY > (frameHeight * 0.75) -> MoveDirection.BACKWARD
            else -> null
        }
    }

    private fun resolveTrackingGuidance(direction: MoveDirection?, nowMs: Long): ScanGuidanceEvent? {
        if (!wasTrackingCard) {
            wasTrackingCard = true
            lastSpokenDirection = direction
            lastGuidanceAtMs = nowMs
            return ScanGuidanceEvent.CardDetected(direction)
        }
        if (direction == null) return null

        val directionChanged = direction != lastSpokenDirection &&
            (nowMs - lastGuidanceAtMs >= DIRECTION_CHANGE_DEBOUNCE_MS)
        val cadenceElapsed = nowMs - lastGuidanceAtMs >= DIRECTION_REPEAT_CADENCE_MS

        return if (directionChanged || cadenceElapsed) {
            lastSpokenDirection = direction
            lastGuidanceAtMs = nowMs
            ScanGuidanceEvent.Aligning(direction)
        } else {
            null
        }
    }

    private fun pushCandidate(pin: String?) {
        if (recentCandidates.size >= CANDIDATE_WINDOW_SIZE) {
            recentCandidates.removeFirst()
        }
        recentCandidates.addLast(pin)
    }

    companion object {
        const val ACTIVE_FRAME_INTERVAL_MS = 110L
        const val COOLDOWN_FRAME_INTERVAL_MS = 160L
        const val IDLE_FRAME_INTERVAL_MS = 400L

        const val IDLE_FPS_THRESHOLD_MS = 2500L
        const val IDLE_TIMEOUT_MS = 60_000L

        const val EMPTY_FIRST_PROMPT_MS = 2000L
        const val EMPTY_REPEAT_PROMPT_MS = 6000L
        const val HOLD_STILL_NUDGE_INTERVAL_MS = 1400L
        const val DIRECTION_CHANGE_DEBOUNCE_MS = 650L
        const val DIRECTION_REPEAT_CADENCE_MS = 1600L

        const val ON_DEMAND_FOCUS_DELAY_MS = 3500L
        const val ON_DEMAND_FOCUS_COOLDOWN_MS = 4500L

        const val LOW_LIGHT_LUMA_THRESHOLD = 45
        const val LOW_LIGHT_HOLD_MS = 1800L

        const val STABILITY_TOLERANCE_RATIO = 0.035f
        const val CANDIDATE_WINDOW_SIZE = 4
    }
}

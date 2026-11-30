package com.abdulaziz.netpass.ui

import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.camera.MoveDirection
import com.abdulaziz.netpass.camera.ScanGuidanceEvent
import com.abdulaziz.netpass.domain.StringResolver
import com.abdulaziz.netpass.feedback.SpeechPriority

internal data class ScanGuidanceFeedback(
    val message: String,
    val priority: SpeechPriority
)

/**
 * Maps camera [ScanGuidanceEvent]s and [MoveDirection]s to localized speech messages and priorities.
 */
internal class ScanGuidanceMapper(
    private val stringResolver: StringResolver
) {

    fun map(event: ScanGuidanceEvent): ScanGuidanceFeedback {
        return when (event) {
            ScanGuidanceEvent.SearchingIdle -> ScanGuidanceFeedback(
                message = stringResolver.get(R.string.msg_guide_place_card),
                priority = SpeechPriority.DIRECTIONAL_REPLACE
            )

            is ScanGuidanceEvent.CardDetected -> {
                val message = if (event.direction != null) {
                    stringResolver.get(
                        R.string.msg_guide_card_detected_with_dir,
                        resolveDirectionText(event.direction)
                    )
                } else {
                    stringResolver.get(R.string.msg_guide_card_detected)
                }
                ScanGuidanceFeedback(
                    message = message,
                    priority = SpeechPriority.DIRECTIONAL_REPLACE
                )
            }

            is ScanGuidanceEvent.Aligning -> ScanGuidanceFeedback(
                message = resolveDirectionText(event.direction),
                priority = SpeechPriority.DIRECTIONAL_REPLACE
            )

            ScanGuidanceEvent.HoldStillLocking -> ScanGuidanceFeedback(
                message = stringResolver.get(R.string.msg_guide_hold_still),
                priority = SpeechPriority.LOCK_INTERRUPT
            )

            ScanGuidanceEvent.HoldStillNudge -> ScanGuidanceFeedback(
                message = stringResolver.get(R.string.msg_guide_hold_still_nudge),
                priority = SpeechPriority.LOCK_INTERRUPT
            )

            ScanGuidanceEvent.CardLost -> ScanGuidanceFeedback(
                message = stringResolver.get(R.string.msg_guide_card_lost),
                priority = SpeechPriority.DIRECTIONAL_REPLACE
            )

            ScanGuidanceEvent.BlankCardBackHint -> ScanGuidanceFeedback(
                message = stringResolver.get(R.string.msg_guide_blank_back),
                priority = SpeechPriority.DIRECTIONAL_REPLACE
            )

            ScanGuidanceEvent.InstantCaptureEmpty -> ScanGuidanceFeedback(
                message = stringResolver.get(R.string.msg_instant_capture_empty),
                priority = SpeechPriority.LOCK_INTERRUPT
            )

            ScanGuidanceEvent.IdleTimeout -> ScanGuidanceFeedback(
                message = stringResolver.get(R.string.msg_idle_timeout),
                priority = SpeechPriority.CRITICAL_FLUSH
            )
        }
    }

    private fun resolveDirectionText(direction: MoveDirection): String {
        val resId = when (direction) {
            MoveDirection.CLOSER -> R.string.msg_dir_closer
            MoveDirection.FARTHER -> R.string.msg_dir_farther
            MoveDirection.LEFT -> R.string.msg_dir_left
            MoveDirection.RIGHT -> R.string.msg_dir_right
            MoveDirection.FORWARD -> R.string.msg_dir_forward
            MoveDirection.BACKWARD -> R.string.msg_dir_backward
        }
        return stringResolver.get(resId)
    }
}

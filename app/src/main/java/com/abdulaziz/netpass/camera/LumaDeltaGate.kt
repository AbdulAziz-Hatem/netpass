package com.abdulaziz.netpass.camera

import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Lightweight Y-plane luminance delta gate that elevates OCR processing from idle (2.5 FPS)
 * to active tracking (~9 FPS) upon meaningful scene changes, and cools back down after
 * [MAX_EMPTY_FRAMES_AFTER_WAKE] consecutive empty frames with a post-cooldown lockout against
 * ambient lighting flicker.
 */
internal class LumaDeltaGate {

    private var previousGrid: IntArray? = null
    private var isWakeElevated: Boolean = false
    private var hadRecentText: Boolean = false
    private var emptyFramesCount: Int = 0
    private var wakeCooldownUntilMs: Long = 0L

    fun reset() {
        previousGrid = null
        isWakeElevated = false
        hadRecentText = false
        emptyFramesCount = 0
        wakeCooldownUntilMs = 0L
    }

    /**
     * Evaluates a downsampled [GRID_SIZE] luma grid before running ML Kit. Returns `true` when
     * the scene changed sharply enough to wake from idle FPS immediately.
     */
    fun evaluatePreOcrMotion(grid: IntArray?, nowMs: Long): Boolean {
        if (grid == null || grid.isEmpty()) return false
        val prev = previousGrid
        previousGrid = grid

        if (isWakeElevated || hadRecentText) {
            return false
        }
        if (prev == null || nowMs < wakeCooldownUntilMs) {
            return false
        }

        return if (computeMeanAbsDelta(prev, grid) >= LUMA_WAKE_DELTA_THRESHOLD) {
            isWakeElevated = true
            emptyFramesCount = 0
            true
        } else {
            false
        }
    }

    /**
     * Updates the adaptive frame interval after an OCR frame result completes.
     */
    fun onOcrOutcome(hasAnyText: Boolean, nowMs: Long): Long {
        if (hasAnyText) {
            isWakeElevated = false
            hadRecentText = true
            emptyFramesCount = 0
            wakeCooldownUntilMs = 0L
            return ScanGuidanceEngine.ACTIVE_FRAME_INTERVAL_MS
        }

        if (isWakeElevated || hadRecentText) {
            emptyFramesCount++
            if (emptyFramesCount >= MAX_EMPTY_FRAMES_AFTER_WAKE) {
                isWakeElevated = false
                hadRecentText = false
                emptyFramesCount = 0
                wakeCooldownUntilMs = nowMs + WAKE_COOLDOWN_MS
                return ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS
            }
            return ScanGuidanceEngine.ACTIVE_FRAME_INTERVAL_MS
        }

        return ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS
    }

    companion object {
        const val GRID_COLS = 8
        const val GRID_ROWS = 6
        const val GRID_SIZE = GRID_COLS * GRID_ROWS
        const val LUMA_WAKE_DELTA_THRESHOLD = 14
        const val MAX_EMPTY_FRAMES_AFTER_WAKE = 3
        const val WAKE_COOLDOWN_MS = 1800L

        internal fun computeMeanAbsDelta(previous: IntArray, current: IntArray): Int {
            val count = minOf(previous.size, current.size)
            if (count <= 0) return 0
            var totalDelta = 0
            for (i in 0 until count) {
                totalDelta += abs(previous[i] - current[i])
            }
            return totalDelta / count
        }

        internal fun sampleYPlaneGrid(
            buffer: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int
        ): IntArray? {
            if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return null
            val dup = buffer.duplicate()
            val limit = dup.limit()
            val grid = IntArray(GRID_SIZE)
            var outIdx = 0

            for (r in 0 until GRID_ROWS) {
                val y = ((r + 0.5) * height / GRID_ROWS).toInt().coerceIn(0, height - 1)
                val rowOffset = y * rowStride
                for (c in 0 until GRID_COLS) {
                    val x = ((c + 0.5) * width / GRID_COLS).toInt().coerceIn(0, width - 1)
                    val idx = rowOffset + x * pixelStride
                    grid[outIdx++] = if (idx in 0 until limit) {
                        dup.get(idx).toInt() and 0xFF
                    } else {
                        0
                    }
                }
            }
            return grid
        }
    }
}

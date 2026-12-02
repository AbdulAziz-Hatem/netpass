package com.abdulaziz.netpass.camera

import android.graphics.ImageFormat
import androidx.camera.core.ImageProxy
import com.abdulaziz.netpass.domain.CardBox
import java.util.Arrays
import kotlin.math.roundToInt

/**
 * Cropped and upscaled grayscale-dominant NV21 frame buffer in sensor orientation.
 */
data class CroppedRoiNv21(
    val nv21Bytes: ByteArray,
    val width: Int,
    val height: Int,
    val sensorCropLeft: Int,
    val sensorCropTop: Int,
    val sensorCropWidth: Int,
    val sensorCropHeight: Int,
    val scaleFactor: Float
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as CroppedRoiNv21
        return nv21Bytes.contentEquals(other.nv21Bytes) &&
            width == other.width &&
            height == other.height &&
            sensorCropLeft == other.sensorCropLeft &&
            sensorCropTop == other.sensorCropTop &&
            sensorCropWidth == other.sensorCropWidth &&
            sensorCropHeight == other.sensorCropHeight &&
            scaleFactor == other.scaleFactor
    }

    override fun hashCode(): Int {
        var result = nv21Bytes.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + sensorCropLeft
        result = 31 * result + sensorCropTop
        result = 31 * result + sensorCropWidth
        result = 31 * result + sensorCropHeight
        result = 31 * result + scaleFactor.hashCode()
        return result
    }
}

/**
 * Pure Y-plane ROI sampling, fast bilinear upscaling + contrast stretching to NV21,
 * and exact rotation-aware coordinate transforms between sensor and upright frame spaces.
 */
object RoiCropper {

    const val DEFAULT_ROI_WIDTH_RATIO = 0.68f
    const val DEFAULT_ROI_HEIGHT_RATIO = 0.44f
    const val DEFAULT_UPSCALE_FACTOR = 1.5f
    private const val DEFAULT_BG_LUMA = 128
    private const val DEFAULT_CONTRAST_DELTA = 0
    private val DEFAULT_LUMA_METRICS = DEFAULT_BG_LUMA to DEFAULT_CONTRAST_DELTA

    private const val FP_BITS = 8
    private const val FP_ONE = 1 shl FP_BITS
    private const val FP_HALF = 1 shl (FP_BITS * 2 - 1)
    private const val LUMA_GRID_SAMPLES = 8 * 5
    private val IDENTITY_LUT = IntArray(256) { it }

    private class ScratchBuffers {
        val lumaSamples = IntArray(LUMA_GRID_SAMPLES)
        val hist = IntArray(256)
        val stretchLut = IntArray(256)
        var croppedY = ByteArray(0)
        var x0Arr = IntArray(0)
        var x1Arr = IntArray(0)
        var wxArr = IntArray(0)

        fun ensureCroppedY(size: Int): ByteArray {
            if (croppedY.size < size) {
                croppedY = ByteArray(size)
            }
            return croppedY
        }

        fun ensureAxisMaps(outW: Int) {
            if (x0Arr.size < outW) {
                x0Arr = IntArray(outW)
                x1Arr = IntArray(outW)
                wxArr = IntArray(outW)
            }
        }
    }

    private val scratchThreadLocal = object : ThreadLocal<ScratchBuffers>() {
        override fun initialValue(): ScratchBuffers = ScratchBuffers()
    }

    private fun scratch(): ScratchBuffers = scratchThreadLocal.get() ?: ScratchBuffers()

    /**
     * Samples a sparse 8x5 grid inside and just around [uprightBox] directly from the
     * raw Y-plane of [imageProxy], returning `(localBgLuma ~ p90, localContrastDelta ~ p90 - p10)`.
     */
    fun sampleBoxLumaMetrics(
        imageProxy: ImageProxy,
        uprightBox: CardBox,
        rotationDegrees: Int
    ): Pair<Int, Int> {
        val sensorW = imageProxy.width
        val sensorH = imageProxy.height
        if (sensorW <= 0 || sensorH <= 0) return DEFAULT_LUMA_METRICS
        if (uprightBox.right <= uprightBox.left || uprightBox.bottom <= uprightBox.top) {
            return DEFAULT_LUMA_METRICS
        }

        val plane = imageProxy.planes.firstOrNull() ?: return DEFAULT_LUMA_METRICS
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (rowStride <= 0 || pixelStride <= 0) return DEFAULT_LUMA_METRICS

        val buffer = plane.buffer.duplicate()
        val limit = buffer.limit()
        if (limit <= 0) return DEFAULT_LUMA_METRICS

        val rot = normalizeRotation(rotationDegrees)
        val isSwapped = rot == 90 || rot == 270
        val fullUprightW = if (isSwapped) sensorH else sensorW
        val fullUprightH = if (isSwapped) sensorW else sensorH

        if (uprightBox.right <= 0 || uprightBox.left >= fullUprightW ||
            uprightBox.bottom <= 0 || uprightBox.top >= fullUprightH
        ) {
            return DEFAULT_LUMA_METRICS
        }

        val boxW = uprightBox.right - uprightBox.left
        val boxH = uprightBox.bottom - uprightBox.top
        val padX = (boxW * 0.12f).roundToInt().coerceIn(4, 24)
        val padY = (boxH * 0.35f).roundToInt().coerceIn(4, 24)

        val uLeft = (uprightBox.left - padX).coerceIn(0, fullUprightW - 1)
        val uRight = (uprightBox.right + padX).coerceIn(uLeft + 1, fullUprightW)
        val uTop = (uprightBox.top - padY).coerceIn(0, fullUprightH - 1)
        val uBottom = (uprightBox.bottom + padY).coerceIn(uTop + 1, fullUprightH)
        val uW = uRight - uLeft
        val uH = uBottom - uTop

        val cols = 8
        val rows = 5
        val samples = scratch().lumaSamples
        var count = 0

        for (r in 0 until rows) {
            val uy = uTop + (((r + 0.5f) * uH) / rows).toInt().coerceIn(0, uH - 1)
            for (c in 0 until cols) {
                val ux = uLeft + (((c + 0.5f) * uW) / cols).toInt().coerceIn(0, uW - 1)
                val (sx, sy) = uprightPointToSensorPoint(ux, uy, rot, sensorW, sensorH)
                if (sx in 0 until sensorW && sy in 0 until sensorH) {
                    val idx = sy * rowStride + sx * pixelStride
                    if (idx in 0 until limit) {
                        samples[count++] = buffer.get(idx).toInt() and 0xFF
                    }
                }
            }
        }

        if (count == 0) return DEFAULT_LUMA_METRICS
        return computeLumaPercentiles(samples, count)
    }

    /**
     * Crops the upright central ROI from the Y-plane of [imageProxy] (without full-frame RGB
     * or JPEG conversions), upscales by [upscaleFactor] to even NV21 dimensions, lightly stretches
     * local contrast, and neutral-fills the UV plane (`0x80`).
     */
    fun cropCentralRoiToNv21(
        imageProxy: ImageProxy,
        rotationDegrees: Int,
        roiWidthRatio: Float = DEFAULT_ROI_WIDTH_RATIO,
        roiHeightRatio: Float = DEFAULT_ROI_HEIGHT_RATIO,
        upscaleFactor: Float = DEFAULT_UPSCALE_FACTOR,
        uprightCenterX: Int? = null,
        uprightCenterY: Int? = null
    ): CroppedRoiNv21? {
        if (imageProxy.format != ImageFormat.YUV_420_888) return null
        val sensorW = imageProxy.width
        val sensorH = imageProxy.height
        if (sensorW < 8 || sensorH < 8) return null

        val plane = imageProxy.planes.firstOrNull() ?: return null
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (rowStride <= 0 || pixelStride <= 0) return null

        val rot = normalizeRotation(rotationDegrees)
        val sensorCrop = computeSensorCropRect(
            sensorWidth = sensorW,
            sensorHeight = sensorH,
            rotationDegrees = rot,
            roiWidthRatio = roiWidthRatio,
            roiHeightRatio = roiHeightRatio,
            uprightCenterX = uprightCenterX,
            uprightCenterY = uprightCenterY
        ) ?: return null

        val cropW = sensorCrop.right - sensorCrop.left
        val cropH = sensorCrop.bottom - sensorCrop.top
        if (cropW < 4 || cropH < 4) return null

        val buffer = plane.buffer.duplicate()
        val limit = buffer.limit()
        val lastRequiredIdx = (sensorCrop.bottom - 1) * rowStride +
            (sensorCrop.right - 1) * pixelStride
        if (lastRequiredIdx < 0 || lastRequiredIdx >= limit) return null

        val croppedY = scratch().ensureCroppedY(cropW * cropH)
        if (pixelStride == 1) {
            for (y in 0 until cropH) {
                val srcOffset = (sensorCrop.top + y) * rowStride + sensorCrop.left
                buffer.position(srcOffset)
                buffer.get(croppedY, y * cropW, cropW)
            }
        } else {
            for (y in 0 until cropH) {
                val srcRowOffset = (sensorCrop.top + y) * rowStride + sensorCrop.left * pixelStride
                val dstRowOffset = y * cropW
                for (x in 0 until cropW) {
                    croppedY[dstRowOffset + x] = buffer.get(srcRowOffset + x * pixelStride)
                }
            }
        }

        return upscaleAndStretchCroppedY(
            croppedY = croppedY,
            sensorCropLeft = sensorCrop.left,
            sensorCropTop = sensorCrop.top,
            sensorCropWidth = cropW,
            sensorCropHeight = cropH,
            upscaleFactor = upscaleFactor
        )
    }

    /**
     * Pure JVM helper that upscales an already-cropped Y plane [croppedY] and produces a valid
     * NV21 byte buffer with even dimensions and neutral (`0x80`) chroma.
     */
    fun upscaleAndStretchCroppedY(
        croppedY: ByteArray,
        sensorCropLeft: Int,
        sensorCropTop: Int,
        sensorCropWidth: Int,
        sensorCropHeight: Int,
        upscaleFactor: Float = DEFAULT_UPSCALE_FACTOR
    ): CroppedRoiNv21? {
        if (sensorCropWidth < 4 || sensorCropHeight < 4) return null
        if (croppedY.size < sensorCropWidth * sensorCropHeight) return null

        val safeScale = upscaleFactor.coerceIn(1.0f, 3.0f)
        val outW = (((sensorCropWidth * safeScale).roundToInt()).coerceAtLeast(2) / 2) * 2
        val outH = (((sensorCropHeight * safeScale).roundToInt()).coerceAtLeast(2) / 2) * 2
        if (outW < 2 || outH < 2) return null

        val scratch = scratch()
        val lut = buildContrastStretchLut(croppedY, sensorCropWidth, sensorCropHeight, scratch)

        scratch.ensureAxisMaps(outW)
        val x0Arr = scratch.x0Arr
        val x1Arr = scratch.x1Arr
        val wxArr = scratch.wxArr
        val maxSrcX = (sensorCropWidth - 1).toFloat()
        for (dx in 0 until outW) {
            val srcX = ((dx + 0.5f) * sensorCropWidth / outW - 0.5f).coerceIn(0f, maxSrcX)
            val x0 = srcX.toInt().coerceIn(0, sensorCropWidth - 1)
            x0Arr[dx] = x0
            x1Arr[dx] = (x0 + 1).coerceAtMost(sensorCropWidth - 1)
            wxArr[dx] = ((srcX - x0) * FP_ONE).roundToInt().coerceIn(0, FP_ONE)
        }

        val ySize = outW * outH
        val nv21 = ByteArray(ySize + ySize / 2)
        val maxSrcY = (sensorCropHeight - 1).toFloat()

        for (dy in 0 until outH) {
            val srcY = ((dy + 0.5f) * sensorCropHeight / outH - 0.5f).coerceIn(0f, maxSrcY)
            val y0 = srcY.toInt().coerceIn(0, sensorCropHeight - 1)
            val y1 = (y0 + 1).coerceAtMost(sensorCropHeight - 1)
            val wy = ((srcY - y0) * FP_ONE).roundToInt().coerceIn(0, FP_ONE)
            val invWy = FP_ONE - wy

            val row0 = y0 * sensorCropWidth
            val row1 = y1 * sensorCropWidth
            val outRow = dy * outW

            for (dx in 0 until outW) {
                val x0 = x0Arr[dx]
                val x1 = x1Arr[dx]
                val wx = wxArr[dx]
                val invWx = FP_ONE - wx

                val p00 = croppedY[row0 + x0].toInt() and 0xFF
                val p01 = croppedY[row0 + x1].toInt() and 0xFF
                val p10 = croppedY[row1 + x0].toInt() and 0xFF
                val p11 = croppedY[row1 + x1].toInt() and 0xFF

                val top = p00 * invWx + p01 * wx
                val bot = p10 * invWx + p11 * wx
                val interp = ((top * invWy + bot * wy + FP_HALF) ushr (FP_BITS * 2)).coerceIn(0, 255)
                nv21[outRow + dx] = lut[interp].toByte()
            }
        }

        Arrays.fill(nv21, ySize, nv21.size, 0x80.toByte())

        return CroppedRoiNv21(
            nv21Bytes = nv21,
            width = outW,
            height = outH,
            sensorCropLeft = sensorCropLeft,
            sensorCropTop = sensorCropTop,
            sensorCropWidth = sensorCropWidth,
            sensorCropHeight = sensorCropHeight,
            scaleFactor = outW.toFloat() / sensorCropWidth.toFloat()
        )
    }

    /**
     * Maps a bounding box returned by ML Kit on a rotated [CroppedRoiNv21] back into
     * full-frame upright coordinates `[0..fullUprightW, 0..fullUprightH]`.
     */
    fun mapRoiBoxToFullUpright(
        roiBox: CardBox,
        crop: CroppedRoiNv21,
        rotationDegrees: Int,
        fullUprightW: Int,
        fullUprightH: Int
    ): CardBox {
        if (fullUprightW <= 0 || fullUprightH <= 0) return roiBox
        val rot = normalizeRotation(rotationDegrees)
        val isSwapped = rot == 90 || rot == 270
        val fullSensorW = if (isSwapped) fullUprightH else fullUprightW
        val fullSensorH = if (isSwapped) fullUprightW else fullUprightH

        val croppedSensorBox = uprightBoxToSensorBox(
            uprightBox = roiBox,
            rotationDegrees = rot,
            sensorWidth = crop.width,
            sensorHeight = crop.height
        )

        val scaleX = if (crop.sensorCropWidth > 0 && crop.width > 0) {
            crop.width.toFloat() / crop.sensorCropWidth.toFloat()
        } else {
            crop.scaleFactor.takeIf { it > 0f } ?: 1f
        }
        val scaleY = if (crop.sensorCropHeight > 0 && crop.height > 0) {
            crop.height.toFloat() / crop.sensorCropHeight.toFloat()
        } else {
            crop.scaleFactor.takeIf { it > 0f } ?: 1f
        }

        val fullSensorBox = CardBox(
            left = crop.sensorCropLeft + (croppedSensorBox.left / scaleX).roundToInt(),
            top = crop.sensorCropTop + (croppedSensorBox.top / scaleY).roundToInt(),
            right = crop.sensorCropLeft + (croppedSensorBox.right / scaleX).roundToInt(),
            bottom = crop.sensorCropTop + (croppedSensorBox.bottom / scaleY).roundToInt()
        )

        val fullUprightBox = sensorBoxToUprightBox(
            sensorBox = fullSensorBox,
            rotationDegrees = rot,
            sensorWidth = fullSensorW,
            sensorHeight = fullSensorH
        )

        val clampedLeft = fullUprightBox.left.coerceIn(0, fullUprightW)
        val clampedTop = fullUprightBox.top.coerceIn(0, fullUprightH)
        val clampedRight = fullUprightBox.right.coerceIn(clampedLeft, fullUprightW)
        val clampedBottom = fullUprightBox.bottom.coerceIn(clampedTop, fullUprightH)
        return CardBox(clampedLeft, clampedTop, clampedRight, clampedBottom)
    }

    /**
     * Computes a sensor-space crop rectangle (aligned to multiples of 4 so 1.5x scaling
     * yields exact even NV21 dimensions) corresponding to the upright ROI.
     */
    fun computeSensorCropRect(
        sensorWidth: Int,
        sensorHeight: Int,
        rotationDegrees: Int,
        roiWidthRatio: Float = DEFAULT_ROI_WIDTH_RATIO,
        roiHeightRatio: Float = DEFAULT_ROI_HEIGHT_RATIO,
        uprightCenterX: Int? = null,
        uprightCenterY: Int? = null
    ): CardBox? {
        if (sensorWidth < 4 || sensorHeight < 4) return null
        val rot = normalizeRotation(rotationDegrees)
        val isSwapped = rot == 90 || rot == 270
        val uprightW = if (isSwapped) sensorHeight else sensorWidth
        val uprightH = if (isSwapped) sensorWidth else sensorHeight

        val targetUW = (uprightW * roiWidthRatio.coerceIn(0.1f, 1.0f)).roundToInt().coerceIn(4, uprightW)
        val targetUH = (uprightH * roiHeightRatio.coerceIn(0.1f, 1.0f)).roundToInt().coerceIn(4, uprightH)

        val cx = (uprightCenterX ?: (uprightW / 2)).coerceIn(0, uprightW)
        val cy = (uprightCenterY ?: (uprightH / 2)).coerceIn(0, uprightH)

        val uLeft = (cx - targetUW / 2).coerceIn(0, uprightW - targetUW)
        val uTop = (cy - targetUH / 2).coerceIn(0, uprightH - targetUH)
        val uprightCrop = CardBox(uLeft, uTop, uLeft + targetUW, uTop + targetUH)

        val rawSensorCrop = uprightBoxToSensorBox(uprightCrop, rot, sensorWidth, sensorHeight)
        val rawW = (rawSensorCrop.right - rawSensorCrop.left).coerceAtMost(sensorWidth)
        val rawH = (rawSensorCrop.bottom - rawSensorCrop.top).coerceAtMost(sensorHeight)
        if (rawW < 4 || rawH < 4) return null

        val alignedW = (rawW / 4) * 4
        val alignedH = (rawH / 4) * 4
        if (alignedW < 4 || alignedH < 4) return null

        val sLeft = (rawSensorCrop.left + (rawW - alignedW) / 2).coerceIn(0, sensorWidth - alignedW)
        val sTop = (rawSensorCrop.top + (rawH - alignedH) / 2).coerceIn(0, sensorHeight - alignedH)
        return CardBox(sLeft, sTop, sLeft + alignedW, sTop + alignedH)
    }

    fun uprightBoxToSensorBox(
        uprightBox: CardBox,
        rotationDegrees: Int,
        sensorWidth: Int,
        sensorHeight: Int
    ): CardBox {
        return when (normalizeRotation(rotationDegrees)) {
            90 -> CardBox(
                left = uprightBox.top,
                top = sensorHeight - uprightBox.right,
                right = uprightBox.bottom,
                bottom = sensorHeight - uprightBox.left
            )
            180 -> CardBox(
                left = sensorWidth - uprightBox.right,
                top = sensorHeight - uprightBox.bottom,
                right = sensorWidth - uprightBox.left,
                bottom = sensorHeight - uprightBox.top
            )
            270 -> CardBox(
                left = sensorWidth - uprightBox.bottom,
                top = uprightBox.left,
                right = sensorWidth - uprightBox.top,
                bottom = uprightBox.right
            )
            else -> uprightBox
        }
    }

    fun sensorBoxToUprightBox(
        sensorBox: CardBox,
        rotationDegrees: Int,
        sensorWidth: Int,
        sensorHeight: Int
    ): CardBox {
        return when (normalizeRotation(rotationDegrees)) {
            90 -> CardBox(
                left = sensorHeight - sensorBox.bottom,
                top = sensorBox.left,
                right = sensorHeight - sensorBox.top,
                bottom = sensorBox.right
            )
            180 -> CardBox(
                left = sensorWidth - sensorBox.right,
                top = sensorHeight - sensorBox.bottom,
                right = sensorWidth - sensorBox.left,
                bottom = sensorHeight - sensorBox.top
            )
            270 -> CardBox(
                left = sensorBox.top,
                top = sensorWidth - sensorBox.right,
                right = sensorBox.bottom,
                bottom = sensorWidth - sensorBox.left
            )
            else -> sensorBox
        }
    }

    fun uprightPointToSensorPoint(
        ux: Int,
        uy: Int,
        rotationDegrees: Int,
        sensorWidth: Int,
        sensorHeight: Int
    ): Pair<Int, Int> {
        return when (normalizeRotation(rotationDegrees)) {
            90 -> uy to (sensorHeight - 1 - ux)
            180 -> (sensorWidth - 1 - ux) to (sensorHeight - 1 - uy)
            270 -> (sensorWidth - 1 - uy) to ux
            else -> ux to uy
        }
    }

    fun computeLumaPercentiles(samples: IntArray, count: Int): Pair<Int, Int> {
        if (count <= 0) return DEFAULT_LUMA_METRICS
        val safeCount = count.coerceAtMost(samples.size)
        Arrays.sort(samples, 0, safeCount)
        val p10Idx = ((safeCount - 1) * 0.10f).roundToInt().coerceIn(0, safeCount - 1)
        val p90Idx = ((safeCount - 1) * 0.90f).roundToInt().coerceIn(0, safeCount - 1)
        val p10 = samples[p10Idx]
        val p90 = samples[p90Idx]
        return p90 to (p90 - p10).coerceAtLeast(0)
    }

    private fun buildContrastStretchLut(
        croppedY: ByteArray,
        width: Int,
        height: Int,
        scratch: ScratchBuffers
    ): IntArray {
        val hist = scratch.hist
        Arrays.fill(hist, 0)
        val stepX = if (width >= 16) 4 else 1
        val stepY = if (height >= 16) 4 else 1
        var total = 0
        var y = 0
        while (y < height) {
            val rowOffset = y * width
            var x = 0
            while (x < width) {
                hist[croppedY[rowOffset + x].toInt() and 0xFF]++
                total++
                x += stepX
            }
            y += stepY
        }

        if (total <= 0) return IDENTITY_LUT

        val targetTail = (total * 0.02f).roundToInt().coerceAtLeast(1)
        var acc = 0
        var p2 = 0
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= targetTail) {
                p2 = i
                break
            }
        }
        acc = 0
        var p98 = 255
        for (i in 255 downTo 0) {
            acc += hist[i]
            if (acc >= targetTail) {
                p98 = i
                break
            }
        }

        val span = p98 - p2
        if (span < 12 || span >= 224) {
            return IDENTITY_LUT
        }

        val gain = (224f / span.toFloat()).coerceIn(1.0f, 2.0f)
        val targetSpan = (span * gain).coerceIn(span.toFloat(), 228f)
        val newMin = minOf(p2.toFloat(), 128f - targetSpan * 0.5f).coerceAtLeast(14f)
        val newMax = (newMin + targetSpan).coerceAtMost(242f)
        val outSpan = (newMax - newMin).coerceAtLeast(1f)

        val lut = scratch.stretchLut
        for (v in 0..255) {
            val mapped = newMin + ((v - p2) * outSpan / span.toFloat())
            lut[v] = mapped.roundToInt().coerceIn(0, 255)
        }
        return lut
    }

    private fun normalizeRotation(rotationDegrees: Int): Int {
        return ((rotationDegrees % 360) + 360) % 360
    }
}

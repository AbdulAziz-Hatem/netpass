package com.abdulaziz.netpass.camera

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.core.content.ContextCompat
import com.abdulaziz.netpass.domain.VoucherValidator
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VoucherAnalyzer(
    context: Context,
    minLen: Int,
    maxLen: Int,
    private val onPinDetected: (String) -> Unit,
    private val onGuidanceEvent: (ScanGuidanceEvent) -> Unit,
    private val onRadarLevelChanged: (RadarLevel) -> Unit,
    private val onLowLightDetected: () -> Unit,
    private val onRequestFocus: () -> Unit
) : ImageAnalysis.Analyzer {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val guidanceEngine = ScanGuidanceEngine()

    private val isAnalyzing = AtomicBoolean(true)
    private val isInstantCaptureRequested = AtomicBoolean(false)
    private val hasDispatchedPin = AtomicBoolean(false)
    private val isCloseRequested = AtomicBoolean(false)
    private val isRecognizerClosed = AtomicBoolean(false)
    private val inFlightFrames = AtomicInteger(0)

    @Volatile
    private var currentMinLen: Int

    @Volatile
    private var currentMaxLen: Int

    @Volatile
    private var minFrameIntervalMs = ScanGuidanceEngine.ACTIVE_FRAME_INTERVAL_MS

    @Volatile
    private var lastAnalyzedFrameTime = 0L

    @Volatile
    private var lastRadarLevel = RadarLevel.IDLE

    private val mainExecutor = ContextCompat.getMainExecutor(context.applicationContext)

    init {
        val (safeMin, safeMax) = VoucherValidator.normalizeBounds(minLen, maxLen)
        currentMinLen = safeMin
        currentMaxLen = safeMax
    }

    fun updateBounds(minLen: Int, maxLen: Int) {
        val (safeMin, safeMax) = VoucherValidator.normalizeBounds(minLen, maxLen)
        currentMinLen = safeMin
        currentMaxLen = safeMax
    }

    fun stop() {
        isAnalyzing.set(false)
    }

    fun close() {
        stop()
        isCloseRequested.set(true)
        if (inFlightFrames.get() == 0) {
            closeRecognizerSafely()
        }
    }

    fun triggerInstantCapture() {
        if (!hasDispatchedPin.get() && isAnalyzing.get()) {
            isInstantCaptureRequested.set(true)
        }
    }

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        val now = System.currentTimeMillis()
        val instantRequested = isInstantCaptureRequested.get()

        if (!isAnalyzing.get() || hasDispatchedPin.get() || isCloseRequested.get() ||
            (!instantRequested && now - lastAnalyzedFrameTime < minFrameIntervalMs)
        ) {
            imageProxy.close()
            return
        }
        lastAnalyzedFrameTime = now

        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val averageLuma = computeAverageLuma(imageProxy)
        val rotation = imageProxy.imageInfo.rotationDegrees
        val frameWidth = if (rotation == 90 || rotation == 270) imageProxy.height else imageProxy.width
        val frameHeight = if (rotation == 90 || rotation == 270) imageProxy.width else imageProxy.height

        val inputImage = try {
            InputImage.fromMediaImage(mediaImage, rotation)
        } catch (e: Exception) {
            Log.w(TAG, "Failed creating InputImage", e)
            imageProxy.close()
            return
        }

        inFlightFrames.incrementAndGet()
        if (isCloseRequested.get() || !isAnalyzing.get()) {
            inFlightFrames.decrementAndGet()
            imageProxy.close()
            if (isCloseRequested.get() && inFlightFrames.get() == 0) {
                closeRecognizerSafely()
            }
            return
        }

        try {
            recognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    if (!isAnalyzing.get() || hasDispatchedPin.get() || isCloseRequested.get()) {
                        return@addOnSuccessListener
                    }

                    val isInstant = isInstantCaptureRequested.getAndSet(false)
                    val bestCandidate = extractBestCandidate(visionText, frameWidth, frameHeight)
                    val fallbackAnchor = selectFallbackAnchorBox(visionText)
                    val frameNow = System.currentTimeMillis()

                    val decision = synchronized(guidanceEngine) {
                        guidanceEngine.onFrame(
                            FrameAnalysisInput(
                                nowMs = frameNow,
                                frameWidth = frameWidth,
                                frameHeight = frameHeight,
                                hasAnyText = visionText.textBlocks.isNotEmpty(),
                                averageLuma = averageLuma,
                                bestCandidate = bestCandidate,
                                fallbackAnchorBox = fallbackAnchor,
                                isInstantCapture = isInstant
                            )
                        )
                    }

                    minFrameIntervalMs = decision.nextMinFrameIntervalMs

                    if (decision.radarLevel != lastRadarLevel) {
                        lastRadarLevel = decision.radarLevel
                        mainExecutor.execute {
                            if (isAnalyzing.get() && !hasDispatchedPin.get()) {
                                onRadarLevelChanged(decision.radarLevel)
                            }
                        }
                    }

                    if (decision.shouldTriggerLowLightTorch) {
                        mainExecutor.execute {
                            if (isAnalyzing.get() && !hasDispatchedPin.get()) {
                                onLowLightDetected()
                            }
                        }
                    }

                    if (decision.shouldRequestOnDemandFocus) {
                        mainExecutor.execute {
                            if (isAnalyzing.get() && !hasDispatchedPin.get()) {
                                onRequestFocus()
                            }
                        }
                    }

                    if (decision.capturedPin != null) {
                        dispatchFinalPin(decision.capturedPin)
                        return@addOnSuccessListener
                    }

                    if (decision.shouldPauseForIdleTimeout) {
                        isAnalyzing.set(false)
                    }

                    decision.guidanceEvent?.let { event ->
                        mainExecutor.execute {
                            if (!hasDispatchedPin.get() &&
                                (isAnalyzing.get() || event == ScanGuidanceEvent.IdleTimeout)
                            ) {
                                onGuidanceEvent(event)
                            }
                        }
                    }
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "ML Kit frame analysis failed", e)
                }
                .addOnCompleteListener {
                    imageProxy.close()
                    if (inFlightFrames.decrementAndGet() == 0 && isCloseRequested.get()) {
                        closeRecognizerSafely()
                    }
                }
        } catch (e: Exception) {
            Log.w(TAG, "Synchronous failure starting ML Kit processing", e)
            imageProxy.close()
            if (inFlightFrames.decrementAndGet() == 0 && isCloseRequested.get()) {
                closeRecognizerSafely()
            }
        }
    }

    private fun dispatchFinalPin(pin: String) {
        if (hasDispatchedPin.compareAndSet(false, true)) {
            isAnalyzing.set(false)
            mainExecutor.execute {
                onPinDetected(pin)
            }
        }
    }

    private fun closeRecognizerSafely() {
        if (isRecognizerClosed.compareAndSet(false, true)) {
            try {
                recognizer.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing ML Kit TextRecognizer", e)
            }
        }
    }

    private fun extractBestCandidate(
        visionText: Text,
        frameWidth: Int,
        frameHeight: Int
    ): CandidateObservation? {
        val min = currentMinLen
        val max = currentMaxLen
        var best: CandidateObservation? = null

        for (block in visionText.textBlocks) {
            val blockText = block.text
            for (line in block.lines) {
                val rect = line.boundingBox ?: continue
                val centerX = rect.centerX()
                val centerY = rect.centerY()
                val isCenterX = centerX in (frameWidth * 0.25).toInt()..(frameWidth * 0.75).toInt()
                val isCenterY = centerY in (frameHeight * 0.20).toInt()..(frameHeight * 0.80).toInt()

                val lineCandidates = VoucherValidator.extractCandidatesFromLine(
                    lineText = line.text,
                    minLen = min,
                    maxLen = max
                )

                for (candidate in lineCandidates) {
                    val score = VoucherValidator.evaluateCandidateScore(
                        candidate = candidate,
                        lineText = line.text,
                        blockText = blockText,
                        lineHeight = rect.height(),
                        isCenteredX = isCenterX,
                        isCenteredY = isCenterY
                    )
                    if (score > 0 && (best == null || score > best.score)) {
                        best = CandidateObservation(
                            pin = candidate,
                            box = BoundingBox(rect.left, rect.top, rect.right, rect.bottom),
                            score = score
                        )
                    }
                }
            }
        }

        return best
    }

    private fun selectFallbackAnchorBox(visionText: Text): BoundingBox? {
        val preferredBlock = visionText.textBlocks
            .filter { it.boundingBox != null }
            .maxByOrNull { block ->
                val text = block.text
                val digitCount = VoucherValidator.normalizeToAsciiDigits(text).length
                val hasDigitsBonus = if (digitCount >= 4) 1000 + digitCount * 10 else 0
                hasDigitsBonus + (block.boundingBox?.height() ?: 0)
            }
        val rect = preferredBlock?.boundingBox ?: return null
        return BoundingBox(rect.left, rect.top, rect.right, rect.bottom)
    }

    private fun computeAverageLuma(imageProxy: ImageProxy): Int? {
        val plane = imageProxy.planes.firstOrNull() ?: return null
        val buffer = plane.buffer.duplicate()
        val width = imageProxy.width
        val height = imageProxy.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return null

        var sum = 0L
        var count = 0
        val stepY = (height / 12).coerceAtLeast(8)
        val stepX = (width / 12).coerceAtLeast(8)
        var y = 0
        while (y < height) {
            val rowOffset = y * rowStride
            var x = 0
            while (x < width) {
                val idx = rowOffset + x * pixelStride
                if (idx in 0 until buffer.limit()) {
                    sum += (buffer.get(idx).toInt() and 0xFF)
                    count++
                }
                x += stepX
            }
            y += stepY
        }
        return if (count > 0) (sum / count).toInt() else null
    }

    companion object {
        private const val TAG = "NetPassAnalyzer"
    }
}

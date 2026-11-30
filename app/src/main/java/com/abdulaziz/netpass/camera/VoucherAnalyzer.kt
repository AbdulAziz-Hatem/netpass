package com.abdulaziz.netpass.camera

import android.content.Context
import android.graphics.ImageFormat
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.core.content.ContextCompat
import com.abdulaziz.netpass.domain.CardBox
import com.abdulaziz.netpass.domain.CardLayoutScorer
import com.abdulaziz.netpass.domain.CardScanEvaluation
import com.abdulaziz.netpass.domain.ElementSegment
import com.abdulaziz.netpass.domain.ObservedLine
import com.abdulaziz.netpass.domain.VoucherValidator
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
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
    private val analysisWorkerExecutor = Executors.newSingleThreadExecutor()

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

        val mediaFormat = mediaImage.format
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

        val frameReleased = AtomicBoolean(false)
        fun releaseFrame() {
            if (frameReleased.compareAndSet(false, true)) {
                try {
                    imageProxy.close()
                } finally {
                    if (inFlightFrames.decrementAndGet() == 0 && isCloseRequested.get()) {
                        closeRecognizerSafely()
                    }
                }
            }
        }

        inFlightFrames.incrementAndGet()
        if (isCloseRequested.get() || !isAnalyzing.get()) {
            releaseFrame()
            return
        }

        try {
            recognizer.process(inputImage)
                .addOnSuccessListener(analysisWorkerExecutor) { visionText ->
                    if (!isAnalyzing.get() || hasDispatchedPin.get() || isCloseRequested.get()) {
                        releaseFrame()
                        return@addOnSuccessListener
                    }

                    val isInstant = isInstantCaptureRequested.getAndSet(false)
                    val pass1Lines = buildObservedLines(
                        visionText = visionText,
                        imageProxy = imageProxy,
                        rotation = rotation,
                        crop = null,
                        fullUprightW = frameWidth,
                        fullUprightH = frameHeight
                    )
                    val pass1Eval = CardLayoutScorer.scoreFrame(
                        lines = pass1Lines,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        minLen = currentMinLen,
                        maxLen = currentMaxLen
                    )
                    val pass1FallbackAnchor = pass1Eval.fallbackAnchor ?: selectFallbackAnchorBox(visionText)

                    val shouldRunPass2 = pass1Eval.bestCandidate == null &&
                        !pass1Eval.hasClippedHeroCandidate &&
                        (isInstant || (visionText.textBlocks.isNotEmpty() &&
                            isAnchorNearCenter(pass1FallbackAnchor, frameWidth, frameHeight))) &&
                        mediaFormat == ImageFormat.YUV_420_888

                    if (shouldRunPass2 && !isRecognizerClosed.get()) {
                        val anchorCenterX = pass1FallbackAnchor?.let { (it.left + it.right) / 2 }
                        val anchorCenterY = pass1FallbackAnchor?.let { (it.top + it.bottom) / 2 }
                        val crop = RoiCropper.cropCentralRoiToNv21(
                            imageProxy = imageProxy,
                            rotationDegrees = rotation,
                            uprightCenterX = anchorCenterX,
                            uprightCenterY = anchorCenterY
                        )
                        if (crop != null) {
                            val roiInputImage = try {
                                InputImage.fromByteArray(
                                    crop.nv21Bytes,
                                    crop.width,
                                    crop.height,
                                    rotation,
                                    InputImage.IMAGE_FORMAT_NV21
                                )
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed creating ROI InputImage", e)
                                null
                            }

                            if (roiInputImage != null &&
                                isAnalyzing.get() &&
                                !hasDispatchedPin.get() &&
                                !isCloseRequested.get()
                            ) {
                                try {
                                    recognizer.process(roiInputImage)
                                        .addOnSuccessListener(analysisWorkerExecutor) { roiVisionText ->
                                            try {
                                                if (!isAnalyzing.get() || hasDispatchedPin.get() || isCloseRequested.get()) {
                                                    return@addOnSuccessListener
                                                }
                                                val roiLines = buildObservedLines(
                                                    visionText = roiVisionText,
                                                    imageProxy = imageProxy,
                                                    rotation = rotation,
                                                    crop = crop,
                                                    fullUprightW = frameWidth,
                                                    fullUprightH = frameHeight
                                                )
                                                val pass2Eval = if (roiLines.isNotEmpty()) {
                                                    CardLayoutScorer.scoreFrame(
                                                        lines = roiLines,
                                                        frameWidth = frameWidth,
                                                        frameHeight = frameHeight,
                                                        minLen = currentMinLen,
                                                        maxLen = currentMaxLen
                                                    )
                                                } else {
                                                    null
                                                }
                                                val finalEval = selectBetterEvaluation(pass1Eval, pass2Eval)
                                                val finalHasAnyText = visionText.textBlocks.isNotEmpty() ||
                                                    roiVisionText.textBlocks.isNotEmpty()
                                                val finalFallback = finalEval.fallbackAnchor
                                                    ?: pass1FallbackAnchor
                                                    ?: selectFallbackAnchorBox(
                                                        visionText = roiVisionText,
                                                        crop = crop,
                                                        rotation = rotation,
                                                        fullUprightW = frameWidth,
                                                        fullUprightH = frameHeight
                                                    )
                                                handleEvaluationResult(
                                                    evaluation = finalEval,
                                                    fallbackAnchor = finalFallback,
                                                    hasAnyText = finalHasAnyText,
                                                    frameWidth = frameWidth,
                                                    frameHeight = frameHeight,
                                                    averageLuma = averageLuma,
                                                    isInstant = isInstant
                                                )
                                            } finally {
                                                releaseFrame()
                                            }
                                        }
                                        .addOnFailureListener(analysisWorkerExecutor) { e ->
                                            Log.w(TAG, "ML Kit Pass 2 ROI analysis failed", e)
                                            try {
                                                if (isAnalyzing.get() && !hasDispatchedPin.get() && !isCloseRequested.get()) {
                                                    handleEvaluationResult(
                                                        evaluation = pass1Eval,
                                                        fallbackAnchor = pass1FallbackAnchor,
                                                        hasAnyText = visionText.textBlocks.isNotEmpty(),
                                                        frameWidth = frameWidth,
                                                        frameHeight = frameHeight,
                                                        averageLuma = averageLuma,
                                                        isInstant = isInstant
                                                    )
                                                }
                                            } finally {
                                                releaseFrame()
                                            }
                                        }
                                        .addOnCanceledListener(analysisWorkerExecutor) {
                                            releaseFrame()
                                        }
                                    return@addOnSuccessListener
                                } catch (e: Exception) {
                                    Log.w(TAG, "Synchronous failure starting ML Kit Pass 2", e)
                                }
                            }
                        }
                    }

                    try {
                        handleEvaluationResult(
                            evaluation = pass1Eval,
                            fallbackAnchor = pass1FallbackAnchor,
                            hasAnyText = visionText.textBlocks.isNotEmpty(),
                            frameWidth = frameWidth,
                            frameHeight = frameHeight,
                            averageLuma = averageLuma,
                            isInstant = isInstant
                        )
                    } finally {
                        releaseFrame()
                    }
                }
                .addOnFailureListener(analysisWorkerExecutor) { e ->
                    Log.w(TAG, "ML Kit frame analysis failed", e)
                    releaseFrame()
                }
                .addOnCanceledListener(analysisWorkerExecutor) {
                    releaseFrame()
                }
        } catch (e: Exception) {
            Log.w(TAG, "Synchronous failure starting ML Kit processing", e)
            releaseFrame()
        }
    }

    private fun handleEvaluationResult(
        evaluation: CardScanEvaluation,
        fallbackAnchor: CardBox?,
        hasAnyText: Boolean,
        frameWidth: Int,
        frameHeight: Int,
        averageLuma: Int?,
        isInstant: Boolean
    ) {
        val safeBest = evaluation.bestCandidate?.takeIf { !it.isEdgeClipped }
        val bestCandidate = if (!evaluation.hasClippedHeroCandidate && safeBest != null) {
            CandidateObservation(
                pin = safeBest.pin,
                box = safeBest.box.toBoundingBox(),
                score = safeBest.score
            )
        } else {
            null
        }
        val hasClippedHero = bestCandidate == null &&
            (evaluation.hasClippedHeroCandidate || evaluation.bestCandidate?.isEdgeClipped == true)
        val effectiveAnchor = if (bestCandidate == null) {
            evaluation.fallbackAnchor ?: evaluation.bestCandidate?.box ?: fallbackAnchor
        } else {
            evaluation.fallbackAnchor ?: fallbackAnchor
        }

        val frameNow = System.currentTimeMillis()
        val decision = synchronized(guidanceEngine) {
            guidanceEngine.onFrame(
                FrameAnalysisInput(
                    nowMs = frameNow,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    hasAnyText = hasAnyText,
                    averageLuma = averageLuma,
                    bestCandidate = bestCandidate,
                    fallbackAnchorBox = effectiveAnchor?.toBoundingBox(),
                    isInstantCapture = isInstant,
                    hasClippedHeroCandidate = hasClippedHero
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
            return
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

    private fun buildObservedLines(
        visionText: Text,
        imageProxy: ImageProxy,
        rotation: Int,
        crop: CroppedRoiNv21?,
        fullUprightW: Int,
        fullUprightH: Int
    ): List<ObservedLine> {
        val lines = ArrayList<ObservedLine>()
        for (block in visionText.textBlocks) {
            val blockText = block.text
            for (line in block.lines) {
                val rect = line.boundingBox ?: continue
                val rawBox = CardBox(rect.left, rect.top, rect.right, rect.bottom)
                val mappedBox = if (crop != null) {
                    RoiCropper.mapRoiBoxToFullUpright(
                        roiBox = rawBox,
                        crop = crop,
                        rotationDegrees = rotation,
                        fullUprightW = fullUprightW,
                        fullUprightH = fullUprightH
                    )
                } else {
                    rawBox
                }
                if (mappedBox.right <= mappedBox.left || mappedBox.bottom <= mappedBox.top) {
                    continue
                }

                val segments = ArrayList<ElementSegment>(line.elements.size)
                for (element in line.elements) {
                    val elRect = element.boundingBox ?: continue
                    val rawElBox = CardBox(elRect.left, elRect.top, elRect.right, elRect.bottom)
                    val mappedElBox = if (crop != null) {
                        RoiCropper.mapRoiBoxToFullUpright(
                            roiBox = rawElBox,
                            crop = crop,
                            rotationDegrees = rotation,
                            fullUprightW = fullUprightW,
                            fullUprightH = fullUprightH
                        )
                    } else {
                        rawElBox
                    }
                    if (mappedElBox.right > mappedElBox.left && mappedElBox.bottom > mappedElBox.top) {
                        segments.add(
                            ElementSegment(
                                text = element.text,
                                left = mappedElBox.left,
                                top = mappedElBox.top,
                                right = mappedElBox.right,
                                bottom = mappedElBox.bottom
                            )
                        )
                    }
                }

                val (localBgLuma, localContrastDelta) = RoiCropper.sampleBoxLumaMetrics(
                    imageProxy = imageProxy,
                    uprightBox = mappedBox,
                    rotationDegrees = rotation
                )

                lines.add(
                    ObservedLine(
                        text = line.text,
                        blockText = blockText,
                        left = mappedBox.left,
                        top = mappedBox.top,
                        right = mappedBox.right,
                        bottom = mappedBox.bottom,
                        elements = segments,
                        localBgLuma = localBgLuma,
                        localContrastDelta = localContrastDelta
                    )
                )
            }
        }
        return lines
    }

    private fun selectBetterEvaluation(
        pass1: CardScanEvaluation,
        pass2: CardScanEvaluation?
    ): CardScanEvaluation {
        if (pass2 == null) return pass1
        if (pass2.bestCandidate != null) return pass2
        if (pass2.hasClippedHeroCandidate) return pass2
        if (pass1.fallbackAnchor == null && pass2.fallbackAnchor != null) return pass2
        return pass1
    }

    private fun isAnchorNearCenter(
        anchor: CardBox?,
        frameWidth: Int,
        frameHeight: Int
    ): Boolean {
        if (anchor == null || frameWidth <= 0 || frameHeight <= 0) return false
        val centerX = (anchor.left + anchor.right) / 2
        val centerY = (anchor.top + anchor.bottom) / 2
        return centerX in (frameWidth * 0.18).toInt()..(frameWidth * 0.82).toInt() &&
            centerY in (frameHeight * 0.18).toInt()..(frameHeight * 0.82).toInt()
    }

    private fun selectFallbackAnchorBox(
        visionText: Text,
        crop: CroppedRoiNv21? = null,
        rotation: Int = 0,
        fullUprightW: Int = 0,
        fullUprightH: Int = 0
    ): CardBox? {
        val preferredBlock = visionText.textBlocks
            .filter { it.boundingBox != null }
            .maxByOrNull { block ->
                val text = block.text
                val digitCount = VoucherValidator.normalizeToAsciiDigits(text).length
                val hasDigitsBonus = if (digitCount >= 4) 1000 + digitCount * 10 else 0
                hasDigitsBonus + (block.boundingBox?.height() ?: 0)
            }
        val rect = preferredBlock?.boundingBox ?: return null
        val box = CardBox(rect.left, rect.top, rect.right, rect.bottom)
        return if (crop != null && fullUprightW > 0 && fullUprightH > 0) {
            RoiCropper.mapRoiBoxToFullUpright(box, crop, rotation, fullUprightW, fullUprightH)
        } else {
            box
        }
    }

    private fun CardBox.toBoundingBox(): BoundingBox = BoundingBox(left, top, right, bottom)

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
            } finally {
                analysisWorkerExecutor.shutdown()
            }
        }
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

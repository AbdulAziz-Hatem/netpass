package com.abdulaziz.netpass.camera

import android.content.Context
import android.graphics.ImageFormat
import android.os.SystemClock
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
    private val lumaDeltaGate = LumaDeltaGate()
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
    private var minFrameIntervalMs = ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS

    @Volatile
    private var lastAnalyzedFrameTime = -ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS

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

    fun resetSession() {
        hasDispatchedPin.set(false)
        isInstantCaptureRequested.set(false)
        minFrameIntervalMs = ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS
        lastAnalyzedFrameTime = -ScanGuidanceEngine.IDLE_FRAME_INTERVAL_MS
        lastRadarLevel = RadarLevel.IDLE
        synchronized(guidanceEngine) {
            guidanceEngine.reset()
            lumaDeltaGate.reset()
        }
        isAnalyzing.set(!isCloseRequested.get())
    }

    fun notifyUserInteraction() {
        val now = SystemClock.elapsedRealtime()
        synchronized(guidanceEngine) {
            guidanceEngine.notifyUserInteraction(now)
        }
    }

    fun stop() {
        isAnalyzing.set(false)
        isInstantCaptureRequested.set(false)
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
        val now = SystemClock.elapsedRealtime()
        if (!isAnalyzing.get() || hasDispatchedPin.get() || isCloseRequested.get()) {
            isInstantCaptureRequested.set(false)
            imageProxy.close()
            return
        }

        val instantRequested = isInstantCaptureRequested.getAndSet(false)
        if (!instantRequested && now - lastAnalyzedFrameTime < minFrameIntervalMs) {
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
        val (averageLuma, sampleGrid) = extractYPlaneStats(imageProxy)
        val wokeFromIdle = synchronized(guidanceEngine) {
            lumaDeltaGate.evaluatePreOcrMotion(sampleGrid, now)
        }
        if (wokeFromIdle) {
            minFrameIntervalMs = ScanGuidanceEngine.ACTIVE_FRAME_INTERVAL_MS
        }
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
        val releaseFrame: () -> Unit = {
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
                    processPass1Success(
                        visionText = visionText,
                        imageProxy = imageProxy,
                        mediaFormat = mediaFormat,
                        rotation = rotation,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        averageLuma = averageLuma,
                        instantRequested = instantRequested,
                        releaseFrame = releaseFrame
                    )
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

    private fun processPass1Success(
        visionText: Text,
        imageProxy: ImageProxy,
        mediaFormat: Int,
        rotation: Int,
        frameWidth: Int,
        frameHeight: Int,
        averageLuma: Int?,
        instantRequested: Boolean,
        releaseFrame: () -> Unit
    ) {
        if (!isAnalyzing.get() || hasDispatchedPin.get() || isCloseRequested.get()) {
            isInstantCaptureRequested.set(false)
            releaseFrame()
            return
        }

        var handoffToPass2 = false
        try {
            val isInstant = instantRequested || isInstantCaptureRequested.getAndSet(false)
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
                val startedPass2 = tryStartPass2(
                    imageProxy = imageProxy,
                    pass1VisionText = visionText,
                    pass1Eval = pass1Eval,
                    pass1FallbackAnchor = pass1FallbackAnchor,
                    rotation = rotation,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    averageLuma = averageLuma,
                    isInstant = isInstant,
                    releaseFrame = releaseFrame
                )
                if (startedPass2) {
                    handoffToPass2 = true
                    return
                }
            }

            handleEvaluationResult(
                evaluation = pass1Eval,
                fallbackAnchor = pass1FallbackAnchor,
                hasAnyText = hasPlausibleCardText(visionText, pass1Eval),
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                averageLuma = averageLuma,
                isInstant = isInstant
            )
        } finally {
            if (!handoffToPass2) {
                releaseFrame()
            }
        }
    }

    private fun tryStartPass2(
        imageProxy: ImageProxy,
        pass1VisionText: Text,
        pass1Eval: CardScanEvaluation,
        pass1FallbackAnchor: CardBox?,
        rotation: Int,
        frameWidth: Int,
        frameHeight: Int,
        averageLuma: Int?,
        isInstant: Boolean,
        releaseFrame: () -> Unit
    ): Boolean {
        val anchorCenterX = pass1FallbackAnchor?.let { (it.left + it.right) / 2 }
        val anchorCenterY = pass1FallbackAnchor?.let { (it.top + it.bottom) / 2 }
        val crop = RoiCropper.cropCentralRoiToNv21(
            imageProxy = imageProxy,
            rotationDegrees = rotation,
            uprightCenterX = anchorCenterX,
            uprightCenterY = anchorCenterY
        ) ?: return false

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
            return false
        }

        if (!isAnalyzing.get() || hasDispatchedPin.get() || isCloseRequested.get()) {
            return false
        }

        return try {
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
                        val finalHasAnyText = hasPlausibleCardText(pass1VisionText, finalEval) ||
                            hasPlausibleCardText(roiVisionText, finalEval)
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
                                hasAnyText = hasPlausibleCardText(pass1VisionText, pass1Eval),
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
            true
        } catch (e: Exception) {
            Log.w(TAG, "Synchronous failure starting ML Kit Pass 2", e)
            false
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

        val frameNow = SystemClock.elapsedRealtime()
        val decision = synchronized(guidanceEngine) {
            val adaptiveIntervalMs = lumaDeltaGate.onOcrOutcome(hasAnyText, frameNow)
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
                    hasClippedHeroCandidate = hasClippedHero,
                    nextFrameIntervalOverrideMs = if (hasAnyText) null else adaptiveIntervalMs
                )
            )
        }

        minFrameIntervalMs = decision.nextMinFrameIntervalMs

        if (decision.radarLevel != lastRadarLevel) {
            lastRadarLevel = decision.radarLevel
            mainExecutor.execute {
                if (isAnalyzing.get() && !hasDispatchedPin.get() && !isCloseRequested.get()) {
                    onRadarLevelChanged(decision.radarLevel)
                }
            }
        }

        if (decision.shouldTriggerLowLightTorch) {
            mainExecutor.execute {
                if (isAnalyzing.get() && !hasDispatchedPin.get() && !isCloseRequested.get()) {
                    onLowLightDetected()
                }
            }
        }

        if (decision.shouldRequestOnDemandFocus) {
            mainExecutor.execute {
                if (isAnalyzing.get() && !hasDispatchedPin.get() && !isCloseRequested.get()) {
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
                if (!hasDispatchedPin.get() && !isCloseRequested.get() &&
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

    private fun hasPlausibleCardText(
        visionText: Text,
        evaluation: CardScanEvaluation
    ): Boolean {
        if (evaluation.bestCandidate != null || evaluation.hasClippedHeroCandidate) return true
        var totalDigits = 0
        for (block in visionText.textBlocks) {
            val text = block.text
            totalDigits += VoucherValidator.normalizeToAsciiDigits(text).length
            if (totalDigits >= 2) return true
            if (text.count { it.isLetterOrDigit() } >= 4) return true
        }
        return false
    }

    private fun selectFallbackAnchorBox(
        visionText: Text,
        crop: CroppedRoiNv21? = null,
        rotation: Int = 0,
        fullUprightW: Int = 0,
        fullUprightH: Int = 0
    ): CardBox? {
        val preferredBlock = visionText.textBlocks
            .filter { block ->
                block.boundingBox != null &&
                    (VoucherValidator.normalizeToAsciiDigits(block.text).length >= 2 ||
                        block.text.count { it.isLetterOrDigit() } >= 3)
            }
            .maxByOrNull { block ->
                val text = block.text
                val digitCount = VoucherValidator.normalizeToAsciiDigits(text).length
                val hasDigitsBonus = if (digitCount >= 2) 1000 + digitCount * 10 else 0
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
        if (isCloseRequested.get()) return
        if (hasDispatchedPin.compareAndSet(false, true)) {
            isAnalyzing.set(false)
            isInstantCaptureRequested.set(false)
            mainExecutor.execute {
                if (!isCloseRequested.get()) {
                    onPinDetected(pin)
                }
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

    private fun extractYPlaneStats(imageProxy: ImageProxy): Pair<Int?, IntArray?> {
        val plane = imageProxy.planes.firstOrNull() ?: return null to null
        val width = imageProxy.width
        val height = imageProxy.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val grid = LumaDeltaGate.sampleYPlaneGrid(
            buffer = plane.buffer,
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = pixelStride
        ) ?: return null to null

        var sum = 0
        for (value in grid) {
            sum += value
        }
        val avg = if (grid.isNotEmpty()) sum / grid.size else null
        return avg to grid
    }

    companion object {
        private const val TAG = "NetPassAnalyzer"
    }
}

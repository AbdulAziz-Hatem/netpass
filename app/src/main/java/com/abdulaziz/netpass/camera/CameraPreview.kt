package com.abdulaziz.netpass.camera

import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "CameraPreview"

@Composable
fun CameraPreview(
    torchEnabled: Boolean,
    zoomRatio: Float,
    instantCaptureTrigger: Int,
    radarEnabled: Boolean,
    radarLevel: RadarLevel,
    minLen: Int,
    maxLen: Int,
    onPinDetected: (String) -> Unit,
    onGuidanceEvent: (ScanGuidanceEvent) -> Unit,
    onRadarLevelChanged: (RadarLevel) -> Unit,
    onLowLightDetected: () -> Unit,
    onRadarPulse: (RadarLevel) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val currentOnPinDetected by rememberUpdatedState(onPinDetected)
    val currentOnGuidanceEvent by rememberUpdatedState(onGuidanceEvent)
    val currentOnRadarLevelChanged by rememberUpdatedState(onRadarLevelChanged)
    val currentOnLowLightDetected by rememberUpdatedState(onLowLightDetected)
    val currentOnRadarPulse by rememberUpdatedState(onRadarPulse)
    val currentZoomRatio by rememberUpdatedState(zoomRatio)

    var camera by remember { mutableStateOf<Camera?>(null) }
    var cameraProviderInstance by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }
    var focusRequestToken by remember { mutableStateOf(0) }
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val isDisposed = remember { AtomicBoolean(false) }

    val analyzer = remember {
        VoucherAnalyzer(
            context = context,
            minLen = minLen,
            maxLen = maxLen,
            onPinDetected = { pin -> currentOnPinDetected(pin) },
            onGuidanceEvent = { event -> currentOnGuidanceEvent(event) },
            onRadarLevelChanged = { level -> currentOnRadarLevelChanged(level) },
            onLowLightDetected = { currentOnLowLightDetected() },
            onRequestFocus = { focusRequestToken++ }
        )
    }

    LaunchedEffect(minLen, maxLen) {
        analyzer.updateBounds(minLen, maxLen)
    }

    LaunchedEffect(instantCaptureTrigger) {
        if (instantCaptureTrigger > 0) {
            focusRequestToken++
            analyzer.triggerInstantCapture()
        }
    }

    LaunchedEffect(focusRequestToken, camera) {
        if (focusRequestToken <= 0) return@LaunchedEffect
        try {
            val cam = camera ?: return@LaunchedEffect
            val pView = previewViewRef ?: return@LaunchedEffect
            if (pView.width > 0 && pView.height > 0) {
                val centerPoint = pView.meteringPointFactory.createPoint(
                    pView.width / 2f,
                    pView.height / 2f
                )
                val action = FocusMeteringAction.Builder(
                    centerPoint,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                )
                    .setAutoCancelDuration(3000, TimeUnit.MILLISECONDS)
                    .build()
                cam.cameraControl.startFocusAndMetering(action)
            }
        } catch (e: Exception) {
            Log.w(TAG, "On-demand center autofocus failed", e)
        }
    }

    LaunchedEffect(torchEnabled, camera) {
        try {
            camera?.let { cam ->
                if (cam.cameraInfo.hasFlashUnit()) {
                    cam.cameraControl.enableTorch(torchEnabled)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed updating torch state=$torchEnabled", e)
        }
    }

    LaunchedEffect(zoomRatio, camera) {
        try {
            camera?.let { cam ->
                val zoomState = cam.cameraInfo.zoomState.value
                val maxZoom = zoomState?.maxZoomRatio ?: 1.0f
                val minZoom = zoomState?.minZoomRatio ?: 1.0f
                cam.cameraControl.setZoomRatio(zoomRatio.coerceIn(minZoom, maxZoom))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed applying zoom ratio=$zoomRatio", e)
        }
    }

    LaunchedEffect(radarEnabled, radarLevel, camera) {
        if (!radarEnabled || camera == null) return@LaunchedEffect
        val intervalMs = when (radarLevel) {
            RadarLevel.IDLE -> 2800L
            RadarLevel.TRACKING_FAR -> 1400L
            RadarLevel.TRACKING_NEAR -> 750L
            RadarLevel.LOCKING -> return@LaunchedEffect
        }
        if (radarLevel != RadarLevel.IDLE) {
            currentOnRadarPulse(radarLevel)
        }
        while (isActive) {
            delay(intervalMs)
            currentOnRadarPulse(radarLevel)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            isDisposed.set(true)
            previewViewRef?.keepScreenOn = false
            analyzer.close()
            try {
                camera?.let { cam ->
                    if (cam.cameraInfo.hasFlashUnit()) {
                        cam.cameraControl.enableTorch(false)
                    }
                }
                cameraProviderInstance?.unbindAll()
            } catch (e: Exception) {
                Log.w(TAG, "Failed releasing camera bindings", e)
            }
            cameraExecutor.shutdown()
        }
    }

    AndroidView(
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                scaleType = PreviewView.ScaleType.FILL_CENTER
                keepScreenOn = true
            }
            previewViewRef = previewView
            val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)

            cameraProviderFuture.addListener({
                if (isDisposed.get() || cameraExecutor.isShutdown) return@addListener
                try {
                    val cameraProvider = cameraProviderFuture.get()
                    if (isDisposed.get() || cameraExecutor.isShutdown) return@addListener
                    cameraProviderInstance = cameraProvider

                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }

                    val analysisResolutionSelector = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(1920, 1080),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()

                    val imageAnalysis = ImageAnalysis.Builder()
                        .setResolutionSelector(analysisResolutionSelector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also {
                            it.setAnalyzer(cameraExecutor, analyzer)
                        }

                    if (isDisposed.get() || cameraExecutor.isShutdown) return@addListener
                    cameraProvider.unbindAll()
                    val boundCamera = cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        imageAnalysis
                    )
                    camera = boundCamera

                    val zoomState = boundCamera.cameraInfo.zoomState.value
                    val maxZoom = zoomState?.maxZoomRatio ?: 1.0f
                    val minZoom = zoomState?.minZoomRatio ?: 1.0f
                    boundCamera.cameraControl.setZoomRatio(currentZoomRatio.coerceIn(minZoom, maxZoom))
                } catch (e: Exception) {
                    Log.w(TAG, "Failed binding CameraX use cases", e)
                }
            }, ContextCompat.getMainExecutor(ctx))

            previewView
        },
        modifier = modifier
            .fillMaxSize()
            .clearAndSetSemantics {}
    )
}

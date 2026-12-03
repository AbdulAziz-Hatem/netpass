package com.abdulaziz.netpass.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.camera.CameraPreview
import com.abdulaziz.netpass.camera.RadarLevel
import com.abdulaziz.netpass.camera.ScanGuidanceEvent
import com.abdulaziz.netpass.ui.EmeraldGreen
import com.abdulaziz.netpass.ui.EmeraldGreenAccessible

@Composable
fun CameraScanOverlay(
    isCameraSleeping: Boolean,
    torchEnabled: Boolean,
    zoomRatio: Float,
    instantCaptureTrigger: Int,
    userInteractionTrigger: Int,
    radarEnabled: Boolean,
    radarLevel: RadarLevel,
    statusMessage: String,
    minLen: Int,
    maxLen: Int,
    onPinDetected: (String) -> Unit,
    onGuidanceEvent: (ScanGuidanceEvent) -> Unit,
    onRadarLevelChanged: (RadarLevel) -> Unit,
    onLowLightDetected: () -> Unit,
    onRadarPulse: (RadarLevel) -> Unit,
    onClose: () -> Unit,
    onToggleZoom: () -> Unit,
    onToggleTorch: () -> Unit,
    onInstantCapture: () -> Unit,
    onResumeFromSleep: () -> Unit,
    onUserInteraction: () -> Unit,
    modifier: Modifier = Modifier
) {
    val closeDesc = stringResource(R.string.cd_close_camera)
    val resumeDesc = stringResource(R.string.cd_resume_camera)
    val zoomDesc = if (zoomRatio >= 1.8f) {
        stringResource(R.string.cd_zoom_macro_active)
    } else {
        stringResource(R.string.cd_zoom_normal_active)
    }
    val torchDesc = if (torchEnabled) {
        stringResource(R.string.cd_torch_off)
    } else {
        stringResource(R.string.cd_torch_on)
    }

    val frameBorderColor = if (radarLevel == RadarLevel.LOCKING) {
        EmeraldGreen
    } else {
        MaterialTheme.colorScheme.primary
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(isCameraSleeping) {
                if (!isCameraSleeping) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        onUserInteraction()
                    }
                }
            }
    ) {
        CameraPreview(
            isCameraSleeping = isCameraSleeping,
            torchEnabled = torchEnabled,
            zoomRatio = zoomRatio,
            instantCaptureTrigger = instantCaptureTrigger,
            userInteractionTrigger = userInteractionTrigger,
            radarEnabled = radarEnabled,
            radarLevel = radarLevel,
            minLen = minLen,
            maxLen = maxLen,
            onPinDetected = onPinDetected,
            onGuidanceEvent = onGuidanceEvent,
            onRadarLevelChanged = onRadarLevelChanged,
            onLowLightDetected = onLowLightDetected,
            onRadarPulse = onRadarPulse
        )

        if (isCameraSleeping) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0F172A))
                    .clickable(onClick = onResumeFromSleep)
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = resumeDesc
                    }
                    .padding(horizontal = 28.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(96.dp)
                            .background(Color(0xFF1D4ED8), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_play_arrow),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(52.dp)
                        )
                    }
                    Text(
                        text = stringResource(R.string.btn_resume_camera),
                        color = Color.White,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = stringResource(R.string.camera_sleep_hint),
                        color = Color(0xFFE2E8F0),
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.Start
            ) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .size(48.dp)
                        .minimumInteractiveComponentSize()
                        .background(Color.Black.copy(alpha = 0.80f), CircleShape)
                        .semantics { contentDescription = closeDesc }
                ) {
                    Icon(painter = painterResource(R.drawable.ic_close), contentDescription = null, tint = Color.White)
                }
            }
            return@Box
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.90f)
                    .height(115.dp)
                    .border(2.5.dp, frameBorderColor, RoundedCornerShape(18.dp))
                    .background(Color.Black.copy(alpha = 0.15f), RoundedCornerShape(18.dp)),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    color = Color.Black.copy(alpha = 0.80f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.clearAndSetSemantics {}
                ) {
                    Text(
                        text = stringResource(R.string.camera_frame_hint),
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .size(48.dp)
                        .minimumInteractiveComponentSize()
                        .background(Color.Black.copy(alpha = 0.80f), CircleShape)
                        .semantics { contentDescription = closeDesc }
                ) {
                    Icon(painter = painterResource(R.drawable.ic_close), contentDescription = null, tint = Color.White)
                }

                Surface(
                    color = Color.Black.copy(alpha = 0.80f),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .clickable(role = Role.Button, onClick = onToggleZoom)
                        .minimumInteractiveComponentSize()
                        .semantics {
                            contentDescription = zoomDesc
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_zoom_in),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (zoomRatio >= 1.8f) {
                                stringResource(R.string.zoom_label_macro)
                            } else {
                                stringResource(R.string.zoom_label_normal)
                            },
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clearAndSetSemantics {}
                        )
                    }
                }

                IconButton(
                    onClick = onToggleTorch,
                    modifier = Modifier
                        .size(48.dp)
                        .minimumInteractiveComponentSize()
                        .background(
                            if (torchEnabled) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.80f),
                            CircleShape
                        )
                        .semantics { contentDescription = torchDesc }
                ) {
                    Icon(
                        painter = painterResource(if (torchEnabled) R.drawable.ic_flash_on else R.drawable.ic_flash_off),
                        contentDescription = null,
                        tint = if (torchEnabled) MaterialTheme.colorScheme.onPrimary else Color.White
                    )
                }
            }

            if (statusMessage.isNotEmpty()) {
                Surface(
                    color = if (radarLevel == RadarLevel.LOCKING) {
                        EmeraldGreenAccessible
                    } else {
                        Color.Black.copy(alpha = 0.80f)
                    },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.clearAndSetSemantics {}
                ) {
                    Text(
                        text = statusMessage,
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(bottom = 32.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            Button(
                onClick = onInstantCapture,
                modifier = Modifier
                    .fillMaxWidth(0.78f)
                    .heightIn(min = 56.dp)
                    .minimumInteractiveComponentSize(),
                shape = RoundedCornerShape(28.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                )
            ) {
                Icon(painter = painterResource(R.drawable.ic_camera), contentDescription = null, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.btn_instant_capture),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

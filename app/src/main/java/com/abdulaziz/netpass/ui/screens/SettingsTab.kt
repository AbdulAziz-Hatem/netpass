package com.abdulaziz.netpass.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.feedback.FeedbackController
import com.abdulaziz.netpass.model.AppSettings
import com.abdulaziz.netpass.ui.screens.settings.AudioSettingsCard
import com.abdulaziz.netpass.ui.screens.settings.HardwareTestbedCard
import com.abdulaziz.netpass.ui.screens.settings.MikrotikSettingsCard
import com.abdulaziz.netpass.ui.screens.settings.PinLengthSettingsCard
import com.abdulaziz.netpass.ui.screens.settings.SettingsQuickLinkCard

@Composable
fun SettingsTab(
    settings: AppSettings,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onSelectTtsEngine: (packageName: String, label: String) -> Unit,
    onSelectTtsVoice: (voiceName: String, displayLabel: String) -> Unit,
    onTestVoice: () -> Unit,
    activeWifiGateway: String,
    feedback: FeedbackController,
    onOpenAbout: () -> Unit,
    onReplayOnboarding: () -> Unit,
    onResetDefaults: () -> Unit,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current

    var installedEngines by remember { mutableStateOf(feedback.getInstalledEngines()) }
    val availableVoices by feedback.availableVoicesFlow.collectAsState()
    var resetGeneration by remember { mutableStateOf(0) }

    DisposableEffect(lifecycleOwner, feedback) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                installedEngines = feedback.getInstalledEngines()
                feedback.getAvailableVoices()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(settings.selectedTtsEngine, settings.voiceAnnounce) {
        installedEngines = feedback.getInstalledEngines()
        feedback.getAvailableVoices()
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Text(
                text = stringResource(R.string.settings_title),
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() }
            )
        }

        item {
            AudioSettingsCard(
                settings = settings,
                installedEngines = installedEngines,
                availableVoices = availableVoices,
                onRefreshEngines = { installedEngines = feedback.getInstalledEngines() },
                onRefreshVoices = { feedback.getAvailableVoices() },
                onUpdateSettings = onUpdateSettings,
                onSelectTtsEngine = onSelectTtsEngine,
                onSelectTtsVoice = onSelectTtsVoice,
                onTestVoice = onTestVoice
            )
        }

        item {
            MikrotikSettingsCard(
                settings = settings,
                activeWifiGateway = activeWifiGateway,
                resetGeneration = resetGeneration,
                onUpdateSettings = onUpdateSettings
            )
        }

        item {
            PinLengthSettingsCard(
                settings = settings,
                resetGeneration = resetGeneration,
                onUpdateSettings = onUpdateSettings
            )
        }

        item {
            HardwareTestbedCard(feedback = feedback)
        }

        item {
            SettingsQuickLinkCard(
                title = stringResource(R.string.card_onboarding_title),
                subtitle = stringResource(R.string.card_onboarding_subtitle),
                icon = ImageVector.vectorResource(R.drawable.ic_help_outline),
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                iconContainerColor = MaterialTheme.colorScheme.primary,
                iconTint = MaterialTheme.colorScheme.onPrimary,
                trailingIconTint = MaterialTheme.colorScheme.primary,
                onClick = onReplayOnboarding
            )
        }

        item {
            SettingsQuickLinkCard(
                title = stringResource(R.string.card_about_title),
                subtitle = stringResource(R.string.card_about_subtitle),
                icon = ImageVector.vectorResource(R.drawable.ic_info),
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                iconContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                trailingIconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                onClick = onOpenAbout
            )
        }

        item {
            OutlinedButton(
                onClick = {
                    resetGeneration++
                    onResetDefaults()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .minimumInteractiveComponentSize(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(painter = painterResource(R.drawable.ic_refresh), contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.btn_reset_defaults))
            }
        }
    }
}

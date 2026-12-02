package com.abdulaziz.netpass.ui.screens

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.speech.tts.Voice
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SettingsVoice
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.domain.GatewayHostValidator
import com.abdulaziz.netpass.domain.VoucherValidator
import com.abdulaziz.netpass.feedback.FeedbackController
import com.abdulaziz.netpass.feedback.TtsEngineItem
import com.abdulaziz.netpass.model.AppSettings
import com.abdulaziz.netpass.ui.components.SensorTestbed
import com.abdulaziz.netpass.ui.components.SettingsSwitchRow

private const val TAG = "SettingsTab"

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
                icon = Icons.Default.HelpOutline,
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
                icon = Icons.Default.Info,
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
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.btn_reset_defaults))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioSettingsCard(
    settings: AppSettings,
    installedEngines: List<TtsEngineItem>,
    availableVoices: List<Voice>,
    onRefreshEngines: () -> Unit,
    onRefreshVoices: () -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onSelectTtsEngine: (packageName: String, label: String) -> Unit,
    onSelectTtsVoice: (voiceName: String, displayLabel: String) -> Unit,
    onTestVoice: () -> Unit
) {
    val context = LocalContext.current
    var engineDropdownExpanded by remember { mutableStateOf(false) }
    var voiceDropdownExpanded by remember { mutableStateOf(false) }
    val defaultEngineLabel = stringResource(R.string.tts_engine_system_default)
    val defaultVoiceLabel = stringResource(R.string.tts_voice_system_default)

    Card(shape = RoundedCornerShape(18.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_section_audio),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics { heading() }
            )

            SettingsSwitchRow(
                title = stringResource(R.string.setting_voice_title),
                subtitle = stringResource(R.string.setting_voice_subtitle),
                checked = settings.voiceAnnounce,
                onToggle = { onUpdateSettings { it.copy(voiceAnnounce = !it.voiceAnnounce) } }
            )

            if (settings.voiceAnnounce) {
                ExposedDropdownMenuBox(
                    expanded = engineDropdownExpanded,
                    onExpandedChange = { expanded ->
                        if (expanded) onRefreshEngines()
                        engineDropdownExpanded = expanded
                    }
                ) {
                    val currentEngineLabel = installedEngines
                        .find { it.packageName == settings.selectedTtsEngine }
                        ?.label
                        ?: if (settings.selectedTtsEngine.isEmpty()) defaultEngineLabel else settings.selectedTtsEngine

                    OutlinedTextField(
                        value = currentEngineLabel,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.setting_tts_engine_label)) },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = engineDropdownExpanded)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                        shape = RoundedCornerShape(12.dp)
                    )

                    ExposedDropdownMenu(
                        expanded = engineDropdownExpanded,
                        onDismissRequest = { engineDropdownExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(defaultEngineLabel, fontWeight = FontWeight.Bold) },
                            onClick = {
                                engineDropdownExpanded = false
                                onSelectTtsEngine("", defaultEngineLabel)
                            }
                        )
                        installedEngines.forEach { engine ->
                            DropdownMenuItem(
                                text = { Text(engine.label) },
                                onClick = {
                                    engineDropdownExpanded = false
                                    onSelectTtsEngine(engine.packageName, engine.label)
                                }
                            )
                        }
                    }
                }

                if (availableVoices.isNotEmpty()) {
                    ExposedDropdownMenuBox(
                        expanded = voiceDropdownExpanded,
                        onExpandedChange = { expanded ->
                            if (expanded) onRefreshVoices()
                            voiceDropdownExpanded = expanded
                        }
                    ) {
                        val currentVoiceLabel = availableVoices
                            .find { it.name == settings.selectedVoiceName }
                            ?.let { formatVoiceLabel(it) }
                            ?: defaultVoiceLabel

                        OutlinedTextField(
                            value = currentVoiceLabel,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(stringResource(R.string.setting_tts_voice_label)) },
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = voiceDropdownExpanded)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                            shape = RoundedCornerShape(12.dp)
                        )

                        ExposedDropdownMenu(
                            expanded = voiceDropdownExpanded,
                            onDismissRequest = { voiceDropdownExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(defaultVoiceLabel, fontWeight = FontWeight.Bold) },
                                onClick = {
                                    voiceDropdownExpanded = false
                                    onSelectTtsVoice("", defaultVoiceLabel)
                                }
                            )
                            availableVoices.forEach { voice ->
                                val label = formatVoiceLabel(voice)
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        voiceDropdownExpanded = false
                                        onSelectTtsVoice(voice.name, label)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = { openAndroidTtsSettings(context) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .minimumInteractiveComponentSize(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Default.SettingsVoice, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.btn_open_android_tts_settings), fontSize = 12.sp)
            }

            SettingsSwitchRow(
                title = stringResource(R.string.setting_radar_title),
                subtitle = stringResource(R.string.setting_radar_subtitle),
                checked = settings.radarSound,
                onToggle = { onUpdateSettings { it.copy(radarSound = !it.radarSound) } }
            )

            Button(
                onClick = onTestVoice,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .minimumInteractiveComponentSize(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.btn_test_voice))
            }
        }
    }
}

@Composable
private fun MikrotikSettingsCard(
    settings: AppSettings,
    activeWifiGateway: String,
    resetGeneration: Int,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit
) {
    var gatewayInput by remember { mutableStateOf(settings.gatewayIp) }

    LaunchedEffect(settings.gatewayIp, resetGeneration) {
        if (gatewayInput != settings.gatewayIp) {
            gatewayInput = settings.gatewayIp
        }
    }

    val isGatewayError = gatewayInput.isNotBlank() &&
        GatewayHostValidator.sanitizeAndValidate(gatewayInput) == null
    val effectiveAutoGateway = activeWifiGateway.ifEmpty { GatewayHostValidator.DEFAULT_GATEWAY }

    Card(shape = RoundedCornerShape(18.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_section_mikrotik),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics { heading() }
            )

            if (activeWifiGateway.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) {}
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(stringResource(R.string.label_connected_wifi_gateway))
                        Text(
                            text = activeWifiGateway,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }

            SettingsSwitchRow(
                title = stringResource(R.string.setting_auto_login_title),
                subtitle = stringResource(R.string.setting_auto_login_subtitle),
                checked = settings.autoLoginOnScan,
                onToggle = { onUpdateSettings { it.copy(autoLoginOnScan = !it.autoLoginOnScan) } }
            )

            OutlinedTextField(
                value = gatewayInput,
                onValueChange = { raw ->
                    gatewayInput = raw
                    if (raw.isBlank() || GatewayHostValidator.sanitizeAndValidate(raw) != null) {
                        val trimmed = raw.trim()
                        onUpdateSettings { it.copy(gatewayIp = trimmed) }
                    }
                },
                label = { Text(stringResource(R.string.label_custom_gateway)) },
                placeholder = {
                    Text(stringResource(R.string.placeholder_auto_gateway, effectiveAutoGateway))
                },
                isError = isGatewayError,
                supportingText = if (isGatewayError) {
                    { Text(stringResource(R.string.error_invalid_gateway)) }
                } else {
                    null
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )
        }
    }
}

private data class PinLengthPreset(
    val min: Int,
    val max: Int,
    val labelRes: Int
)

private val PIN_LENGTH_PRESETS = listOf(
    PinLengthPreset(min = 7, max = 7, labelRes = R.string.preset_pin_7),
    PinLengthPreset(min = 10, max = 10, labelRes = R.string.preset_pin_10),
    PinLengthPreset(min = 12, max = 12, labelRes = R.string.preset_pin_12),
    PinLengthPreset(min = 7, max = 14, labelRes = R.string.preset_pin_auto)
)

@Composable
private fun PinLengthSettingsCard(
    settings: AppSettings,
    resetGeneration: Int,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit
) {
    var minLenInput by remember { mutableStateOf(settings.minLen.toString()) }
    var maxLenInput by remember { mutableStateOf(settings.maxLen.toString()) }

    LaunchedEffect(settings.minLen, settings.maxLen, resetGeneration) {
        val targetMin = settings.minLen.toString()
        if (minLenInput != targetMin) {
            minLenInput = targetMin
        }
        val targetMax = settings.maxLen.toString()
        if (maxLenInput != targetMax) {
            maxLenInput = targetMax
        }
    }

    val parsedMin = minLenInput.toIntOrNull()
    val parsedMax = maxLenInput.toIntOrNull()
    val isLengthRangeError = parsedMin == null ||
        parsedMax == null ||
        parsedMin !in VoucherValidator.MIN_ALLOWED_LENGTH..VoucherValidator.MAX_ALLOWED_LENGTH ||
        parsedMax !in VoucherValidator.MIN_ALLOWED_LENGTH..VoucherValidator.MAX_ALLOWED_LENGTH ||
        parsedMin > parsedMax

    fun commitRangeIfValid(minText: String, maxText: String) {
        val minVal = minText.toIntOrNull()
        val maxVal = maxText.toIntOrNull()
        if (minVal != null &&
            maxVal != null &&
            minVal in VoucherValidator.MIN_ALLOWED_LENGTH..VoucherValidator.MAX_ALLOWED_LENGTH &&
            maxVal in VoucherValidator.MIN_ALLOWED_LENGTH..VoucherValidator.MAX_ALLOWED_LENGTH &&
            minVal <= maxVal
        ) {
            onUpdateSettings { it.copy(minLen = minVal, maxLen = maxVal) }
        }
    }

    Card(shape = RoundedCornerShape(18.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_section_pin_length),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics { heading() }
            )

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PIN_LENGTH_PRESETS.chunked(2).forEach { rowPresets ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowPresets.forEach { preset ->
                            val isSelected = settings.minLen == preset.min && settings.maxLen == preset.max
                            val onPresetClick = {
                                val minText = preset.min.toString()
                                val maxText = preset.max.toString()
                                minLenInput = minText
                                maxLenInput = maxText
                                commitRangeIfValid(minText, maxText)
                            }
                            val btnModifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .minimumInteractiveComponentSize()
                                .semantics { selected = isSelected }
                            val btnShape = RoundedCornerShape(12.dp)

                            if (isSelected) {
                                FilledTonalButton(
                                    onClick = onPresetClick,
                                    modifier = btnModifier,
                                    shape = btnShape
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(preset.labelRes),
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            } else {
                                OutlinedButton(
                                    onClick = onPresetClick,
                                    modifier = btnModifier,
                                    shape = btnShape
                                ) {
                                    Text(text = stringResource(preset.labelRes))
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = minLenInput,
                    onValueChange = { raw ->
                        val filtered = VoucherValidator.normalizeToAsciiDigits(raw).take(2)
                        minLenInput = filtered
                        commitRangeIfValid(filtered, maxLenInput)
                    },
                    label = { Text(stringResource(R.string.label_min_length)) },
                    isError = isLengthRangeError,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                )

                OutlinedTextField(
                    value = maxLenInput,
                    onValueChange = { raw ->
                        val filtered = VoucherValidator.normalizeToAsciiDigits(raw).take(2)
                        maxLenInput = filtered
                        commitRangeIfValid(minLenInput, filtered)
                    },
                    label = { Text(stringResource(R.string.label_max_length)) },
                    isError = isLengthRangeError,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                )
            }

            if (isLengthRangeError) {
                Text(
                    text = stringResource(R.string.error_pin_length_range),
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
private fun HardwareTestbedCard(feedback: FeedbackController) {
    Card(shape = RoundedCornerShape(18.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_section_hardware),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics { heading() }
            )
            SensorTestbed(
                feedback = feedback,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun SettingsQuickLinkCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    containerColor: Color,
    iconContainerColor: Color,
    iconTint: Color,
    trailingIconTint: Color,
    onClick: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                role = Role.Button
            }
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .background(iconContainerColor, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Text(
                    text = subtitle,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = null,
                tint = trailingIconTint
            )
        }
    }
}

private fun formatVoiceLabel(voice: Voice): String {
    return "${voice.locale.displayLanguage} (${voice.locale.language}) - ${voice.name}"
}

private fun openAndroidTtsSettings(context: Context) {
    try {
        context.startActivity(Intent("com.android.settings.TTS_SETTINGS"))
    } catch (e: Exception) {
        Log.w(TAG, "Direct TTS settings intent unavailable; falling back to system settings", e)
        try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS))
        } catch (fallbackError: Exception) {
            Log.w(TAG, "Unable to open system settings", fallbackError)
        }
    }
}

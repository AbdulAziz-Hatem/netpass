package com.abdulaziz.netpass.ui.screens.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SettingsVoice
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.feedback.TtsEngineItem
import com.abdulaziz.netpass.feedback.TtsVoiceItem
import com.abdulaziz.netpass.model.AppSettings
import com.abdulaziz.netpass.ui.components.SettingsSwitchRow

private const val TAG = "AudioSettingsCard"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudioSettingsCard(
    settings: AppSettings,
    installedEngines: List<TtsEngineItem>,
    availableVoices: List<TtsVoiceItem>,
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

private fun formatVoiceLabel(voice: TtsVoiceItem): String {
    return "${voice.displayLanguage} (${voice.languageCode}) - ${voice.name}"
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

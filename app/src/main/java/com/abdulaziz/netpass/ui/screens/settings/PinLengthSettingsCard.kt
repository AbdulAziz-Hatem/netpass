package com.abdulaziz.netpass.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.domain.VoucherValidator
import com.abdulaziz.netpass.model.AppSettings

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
internal fun PinLengthSettingsCard(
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

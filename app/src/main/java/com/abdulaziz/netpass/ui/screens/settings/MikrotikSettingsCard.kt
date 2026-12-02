package com.abdulaziz.netpass.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.domain.GatewayHostValidator
import com.abdulaziz.netpass.model.AppSettings
import com.abdulaziz.netpass.ui.components.SettingsSwitchRow

@Composable
internal fun MikrotikSettingsCard(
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

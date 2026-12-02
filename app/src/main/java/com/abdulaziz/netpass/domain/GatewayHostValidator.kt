package com.abdulaziz.netpass.domain

import java.util.Locale

object GatewayHostValidator {

    const val DEFAULT_GATEWAY = "10.0.0.1"

    private val IPV4_REGEX = Regex("""^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$""")
    private val HOSTNAME_LABEL_REGEX = Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$""")

    fun sanitizeAndValidate(rawHost: String): String? {
        val trimmed = rawHost.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        if (trimmed.contains('/') || trimmed.contains('?') || trimmed.contains('#') ||
            trimmed.contains('@') || trimmed.contains('\\')
        ) {
            return null
        }

        val colonCount = trimmed.count { it == ':' }
        if (colonCount > 1) return null

        val hostPart: String
        val portPart: String?
        if (colonCount == 1) {
            val idx = trimmed.indexOf(':')
            hostPart = trimmed.substring(0, idx)
            portPart = trimmed.substring(idx + 1)
            parseAsciiPort(portPart) ?: return null
        } else {
            hostPart = trimmed
            portPart = null
        }

        val normalizedHost = hostPart.lowercase(Locale.ROOT)
        if (!isValidIpv4(normalizedHost) && !isValidHostname(normalizedHost)) {
            return null
        }

        return if (portPart != null) "$normalizedHost:$portPart" else normalizedHost
    }

    fun resolveTargetHost(
        customGateway: String,
        detectedGateway: String,
        defaultGateway: String = DEFAULT_GATEWAY
    ): String? {
        if (customGateway.isNotBlank()) {
            return sanitizeAndValidate(customGateway)
        }
        val validDetected = sanitizeAndValidate(detectedGateway)
        if (validDetected != null) {
            return validDetected
        }
        return sanitizeAndValidate(defaultGateway)
    }

    private fun parseAsciiPort(portPart: String): Int? {
        if (portPart.isEmpty() || portPart.length > 5 || portPart.startsWith('0')) return null
        if (portPart.any { it !in '0'..'9' }) return null
        val portNum = portPart.toIntOrNull() ?: return null
        return portNum.takeIf { it in 1..65535 }
    }

    private fun isValidIpv4(host: String): Boolean {
        val match = IPV4_REGEX.matchEntire(host) ?: return false
        val octets = IntArray(4)
        for (idx in 1..4) {
            val octet = match.groupValues[idx]
            if (octet.length > 1 && octet.startsWith('0')) return false
            val value = octet.toIntOrNull() ?: return false
            if (value !in 0..255) return false
            octets[idx - 1] = value
        }
        val a = octets[0]
        val b = octets[1]
        if (a == 0 || a == 127 || (a == 169 && b == 254) || a >= 224) {
            return false
        }
        return true
    }

    private fun isValidHostname(host: String): Boolean {
        if (host.length !in 1..253) return false
        if (host.startsWith('.') || host.endsWith('.')) return false
        if (host == "localhost" || host.endsWith(".localhost")) return false
        val labels = host.split('.')
        // Purely numeric TLD is not a valid DNS hostname; malformed IPv4 like 999.1.1.1 must fail here.
        if (labels.last().all { it in '0'..'9' }) return false
        return labels.all { HOSTNAME_LABEL_REGEX.matches(it) }
    }
}

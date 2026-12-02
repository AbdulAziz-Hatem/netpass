package com.abdulaziz.netpass.domain

internal object VoucherPatternFilter {

    private val DATE_SPLIT_REGEX = Regex("""\s*[/-]\s*""")
    private val WHITESPACE_SPLIT_REGEX = Regex("""\s+""")
    private val SERIAL_LABEL_PREFIX_REGEX = Regex(
        """(?i)(?<![A-Za-z0-9\u0600-\u06FF])(?:#|no\s*(?::|\.)|s\s*/\s*n\s*(?::|\.)?|sn\s*(?::|\.)?|barcode\s*(?::|\.)?|id\s*(?::|\.)|serial\s*(?:no\.?|#)?\s*(?::|\.)?|رقم\s*(?:التسلسل|تسلسلي|السيريال|الباركود)\s*(?::|\.)?|تسلسلي\s*(?::|\.)?|سيريال\s*(?::|\.)?|باركود\s*(?::|\.)?)[\s|\[\]]*"""
    )

    private val YEMEN_MOBILE_REGEX = Regex("""^(?:77|78|73|71|70)\d{7}$""")
    private val YEMEN_LANDLINE_REGEX = Regex("""^0[1-7]\d{6}$""")
    private val INTL_PHONE_REGEX = Regex("""^(?:00)?967(?:7[01378]\d{7}|0?[1-7]\d{6})$""")
    private val SERVICE_CODE_REGEX = Regex("""^(101|102|107|501|601|701|800)\d*$""")
    private val CALENDAR_YEAR_REGEX = Regex("""^(202[4-9]|203[0-5])$""")

    private val IPV4_CANDIDATE_REGEX = Regex("""(?<!\d)\d{1,3}(?:\.\d{1,3}){3}(?!\d)""")
    private val DATE_CANDIDATE_REGEX = Regex(
        """(?<!\d)(?:\d{4}\s*[/-]\s*\d{1,2}\s*[/-]\s*\d{1,2}|\d{1,2}\s*[/-]\s*\d{1,2}\s*[/-]\s*\d{2,4})(?!\d)"""
    )
    private val SPACED_DATE_REGEX = Regex(
        """(?<!\d)(?:\d{4}\s+\d{1,2}\s+\d{1,2}|\d{1,2}\s+\d{1,2}\s+\d{4})(?!\d)"""
    )
    private val TIME_CANDIDATE_REGEX = Regex("""(?<!\d)\d{1,2}:\d{2}(?::\d{2})?(?!\d)""")
    private val UNIT_DECIMAL_REGEX = Regex(
        """(?i)(?<!\d)\d+(?:\.\d{1,2})?\s*(?:mbps|kbps|mb|gb|kb|tb|yer|yr|ry|hrs|hr|days|day|h|d|ريال|ميجا|جيجا|كيلو|ساعة|ساعات|يوم|أيام|ايام)(?![A-Za-z0-9\u0600-\u06FF])"""
    )

    val ROUND_DENOMINATIONS = setOf(
        "50", "100", "150", "200", "250", "300", "350", "400", "500", "600",
        "700", "750", "800", "1000", "1200", "1500", "2000", "2500", "3000",
        "4000", "5000", "10000"
    )

    fun isCalendarYear(digits: String): Boolean {
        return digits.length == 4 && CALENDAR_YEAR_REGEX.matches(digits)
    }

    fun isLikelyDenomination(digits: String): Boolean {
        val normalized = OcrTextSanitizer.convertEasternDigitsPreservingText(digits).trim()
        return normalized in ROUND_DENOMINATIONS
    }

    fun isLikelyPhone(digits: String): Boolean {
        return YEMEN_MOBILE_REGEX.matches(digits) ||
            YEMEN_LANDLINE_REGEX.matches(digits) ||
            INTL_PHONE_REGEX.matches(digits)
    }

    fun isLikelySerialToken(lineText: String, candidate: String): Boolean {
        val cleanCandidate = OcrTextSanitizer.normalizeToAsciiDigits(candidate)
        if (cleanCandidate.isEmpty()) return false
        if (cleanCandidate.length <= 6 && cleanCandidate.startsWith("00")) return true

        val normalizedLine = OcrTextSanitizer.convertEasternDigitsPreservingText(lineText)
        val repairedLine = OcrTextSanitizer.repairMixedDigitTokens(
            OcrTextSanitizer.stripBorderArtifacts(normalizedLine)
        )
        return hasSerialMatch(normalizedLine, cleanCandidate) ||
            (repairedLine != normalizedLine && hasSerialMatch(repairedLine, cleanCandidate))
    }

    fun isValidPin(
        digits: String,
        minLen: Int,
        maxLen: Int
    ): Boolean {
        val (safeMin, safeMax) = VoucherValidator.normalizeBounds(minLen, maxLen)
        if (digits.length !in safeMin..safeMax) return false
        if (!digits.all { it in '0'..'9' }) return false
        if (digits.all { it == digits[0] }) return false
        if (digits.startsWith("0000")) return false
        if (isLikelyPhone(digits)) return false
        if (SERVICE_CODE_REGEX.matches(digits)) return false
        if (isCalendarYear(digits)) return false
        return true
    }

    fun maskNonVoucherPatternsPreservingLength(text: String): String {
        var result = IPV4_CANDIDATE_REGEX.replace(text) { match ->
            val octets = match.value.split('.')
            val isValidIpv4 = octets.size == 4 && octets.all { part ->
                val value = part.toIntOrNull()
                value != null && value in 0..255 && (part.length == 1 || !part.startsWith('0'))
            }
            if (isValidIpv4) " ".repeat(match.value.length) else match.value
        }

        result = DATE_CANDIDATE_REGEX.replace(result) { match ->
            val parts = match.value.split(DATE_SPLIT_REGEX).mapNotNull { it.toIntOrNull() }
            val isCalendarDate = parts.size == 3 && isPlausibleDateParts(parts)
            if (isCalendarDate) " ".repeat(match.value.length) else match.value
        }

        result = SPACED_DATE_REGEX.replace(result) { match ->
            val parts = match.value.trim().split(WHITESPACE_SPLIT_REGEX).mapNotNull { it.toIntOrNull() }
            val isSpacedDate = parts.size == 3 && isPlausibleSpacedDateParts(parts)
            if (isSpacedDate) " ".repeat(match.value.length) else match.value
        }

        result = TIME_CANDIDATE_REGEX.replace(result) { match ->
            val parts = match.value.split(':').mapNotNull { it.toIntOrNull() }
            val isTime = parts.size in 2..3 && parts[0] in 0..23 && parts[1] in 0..59 &&
                (parts.size < 3 || parts[2] in 0..59)
            if (isTime) " ".repeat(match.value.length) else match.value
        }

        return UNIT_DECIMAL_REGEX.replace(result) { match ->
            " ".repeat(match.value.length)
        }
    }

    private fun hasSerialMatch(line: String, cleanCandidate: String): Boolean {
        return SERIAL_LABEL_PREFIX_REGEX.findAll(line).any { match ->
            matchesSeparatedDigitsAt(line, match.range.last + 1, cleanCandidate)
        }
    }

    private fun matchesSeparatedDigitsAt(
        line: String,
        startIndex: Int,
        digits: String
    ): Boolean {
        var pos = startIndex
        if (pos >= line.length || line[pos] != digits[0]) return false
        pos++

        for (digitIdx in 1 until digits.length) {
            while (pos < line.length && isDigitJoinSeparator(line[pos])) {
                pos++
            }
            if (pos >= line.length || line[pos] != digits[digitIdx]) return false
            pos++
        }

        return pos >= line.length || line[pos] !in '0'..'9'
    }

    private fun isDigitJoinSeparator(ch: Char): Boolean {
        return ch.isWhitespace() || ch == '-' || ch == '_' || ch == '.' || ch == ':'
    }

    private fun isPlausibleDateParts(parts: List<Int>): Boolean {
        val (first, second, third) = parts
        val hasYearFirst = first in 2020..2035 && second in 1..12 && third in 1..31
        val hasYearLast = third in 2020..2035 &&
            ((first in 1..31 && second in 1..12) || (first in 1..12 && second in 1..31))
        val hasShortYearLast = third in 20..35 && first in 1..31 && second in 1..12
        return hasYearFirst || hasYearLast || hasShortYearLast
    }

    private fun isPlausibleSpacedDateParts(parts: List<Int>): Boolean {
        val (first, second, third) = parts
        val hasYearFirst = first in 2020..2035 && second in 1..12 && third in 1..31
        val hasYearLast = third in 2020..2035 &&
            ((first in 1..31 && second in 1..12) || (first in 1..12 && second in 1..31))
        return hasYearFirst || hasYearLast
    }
}

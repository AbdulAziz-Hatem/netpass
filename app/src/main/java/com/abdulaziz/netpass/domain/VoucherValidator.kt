package com.abdulaziz.netpass.domain

object VoucherValidator {

    const val MIN_ALLOWED_LENGTH = 4
    const val MAX_ALLOWED_LENGTH = 20

    private val DIGIT_SEPARATOR_REGEX = Regex("""(?<=\d)[\s\-_.:/]+(?=\d)""")
    private val PHONE_NUMBER_REGEX = Regex("""^(77|78|73|71|70|01|02|03|04|05|06|07)\d{6,8}$""")
    private val INTL_PHONE_REGEX = Regex("""^(?:00)?967\d{8,9}$""")
    private val SERVICE_CODE_REGEX = Regex("""^(101|102|107|501|601|701|800)\d*$""")
    private val CALENDAR_YEAR_REGEX = Regex("""^(202[4-9]|203[0-5])$""")

    private val IPV4_CANDIDATE_REGEX = Regex("""(?<!\d)\d{1,3}(?:\.\d{1,3}){3}(?!\d)""")
    private val DATE_CANDIDATE_REGEX = Regex("""(?<!\d)(?:\d{4}[/-]\d{1,2}[/-]\d{1,2}|\d{1,2}[/-]\d{1,2}[/-]\d{2,4})(?!\d)""")
    private val TIME_CANDIDATE_REGEX = Regex("""(?<!\d)\d{1,2}:\d{2}(?::\d{2})?(?!\d)""")
    private val UNIT_DECIMAL_REGEX = Regex("""(?i)(?<!\d)\d+\.\d{1,2}\s*(?:mb|gb|kb|tb|mbps|kbps|yer|yr|ريال|ميجا|جيجا)""")
    private val ALNUM_TOKEN_REGEX = Regex("""[A-Za-z0-9|]+""")
    private val OCR_CONFUSABLE_CHARS = setOf('O', 'o', 'I', 'l', '|', 'S', 's', 'B')

    private val POSITIVE_CONTEXT_KEYWORDS = listOf(
        "رمز", "الرمز", "كود", "الكود", "كرت", "الكرت", "سري", "السري",
        "دخول", "الدخول", "مستخدم", "المستخدم", "pin", "code", "pass",
        "password", "user", "voucher", "card"
    )

    private val NEGATIVE_CONTEXT_KEYWORDS = listOf(
        "هاتف", "تلفون", "موبايل", "جوال", "اتصال", "تواصل", "خدمة", "عملاء",
        "دعم", "شكاوى", "مبيعات", "استفسار", "تسلسلي", "تسلسل", "سيريال",
        "باركود", "barcode", "رقم", "tel", "phone", "mobile", "sn", "s/n",
        "serial", "no", "call", "ريال", "yer", "yr", "ميجا", "جيجا", "mb",
        "gb", "ساعة", "يوم"
    )

    private val ROUND_DENOMINATIONS = setOf(
        "100", "200", "250", "300", "500", "1000", "1500", "2000", "2500", "3000", "5000", "10000"
    )

    fun normalizeBounds(minLen: Int, maxLen: Int): Pair<Int, Int> {
        val safeMin = minLen.coerceIn(MIN_ALLOWED_LENGTH, MAX_ALLOWED_LENGTH)
        val safeMax = maxLen.coerceIn(safeMin, MAX_ALLOWED_LENGTH)
        return safeMin to safeMax
    }

    fun normalizeToAsciiDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '٠'..'٩' -> sb.append(('0'.code + (ch - '٠')).toChar())
                in '۰'..'۹' -> sb.append(('0'.code + (ch - '۰')).toChar())
                in '0'..'9' -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun convertEasternDigitsPreservingText(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '٠'..'٩' -> sb.append(('0'.code + (ch - '٠')).toChar())
                in '۰'..'۹' -> sb.append(('0'.code + (ch - '۰')).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun formatPinForSpeech(pin: String, isArabic: Boolean = true): String {
        val clean = normalizeToAsciiDigits(pin)
        if (clean.isEmpty()) return pin
        val sep = if (isArabic) "، " else ", "
        return clean.toCharArray().joinToString(sep)
    }

    fun cleanOcrMistakes(text: String): String {
        return repairMixedDigitTokens(convertEasternDigitsPreservingText(text))
    }

    fun isValidPin(
        digits: String,
        minLen: Int = MIN_ALLOWED_LENGTH,
        maxLen: Int = 16
    ): Boolean {
        val (safeMin, safeMax) = normalizeBounds(minLen, maxLen)
        if (digits.length !in safeMin..safeMax) return false
        if (!digits.all { it in '0'..'9' }) return false
        if (digits.all { it == digits[0] }) return false
        if (digits.startsWith("0000")) return false
        if (PHONE_NUMBER_REGEX.matches(digits) || INTL_PHONE_REGEX.matches(digits)) return false
        if (SERVICE_CODE_REGEX.matches(digits)) return false
        if (digits.length == 4 && CALENDAR_YEAR_REGEX.matches(digits)) return false
        return true
    }

    fun evaluateCandidateScore(
        candidate: String,
        lineText: String,
        blockText: String,
        lineHeight: Int,
        isCenteredX: Boolean,
        isCenteredY: Boolean
    ): Int {
        if (candidate.length == 4 && CALENDAR_YEAR_REGEX.matches(candidate)) {
            return -999
        }

        if (candidate.all { it == candidate[0] }) {
            return -999
        }

        var score = 100

        if (PHONE_NUMBER_REGEX.matches(candidate) || INTL_PHONE_REGEX.matches(candidate)) {
            score -= 150
        }

        if (candidate.startsWith("0000") || candidate.startsWith("000")) {
            score -= 160
        }

        if (ROUND_DENOMINATIONS.contains(candidate)) {
            score -= 120
        }

        val lowerLine = lineText.lowercase()
        val lowerBlock = blockText.lowercase()

        when {
            NEGATIVE_CONTEXT_KEYWORDS.any { lowerLine.contains(it) } -> score -= 120
            NEGATIVE_CONTEXT_KEYWORDS.any { lowerBlock.contains(it) } -> score -= 50
        }

        when {
            POSITIVE_CONTEXT_KEYWORDS.any { lowerLine.contains(it) } -> score += 100
            POSITIVE_CONTEXT_KEYWORDS.any { lowerBlock.contains(it) } -> score += 55
        }

        if (isCenteredX) score += 30
        if (isCenteredY) score += 30

        score += lineHeight.coerceAtMost(50)

        // الأوزان المعيارية لأطوال كروت الميكروتك الشائعة
        when (candidate.length) {
            10, 12, 14 -> score += 45
            8, 16 -> score += 30
            6 -> score += 15
            else -> Unit
        }

        return score
    }

    fun extractCandidatesFromLine(
        lineText: String,
        minLen: Int = MIN_ALLOWED_LENGTH,
        maxLen: Int = 16
    ): List<String> {
        val (safeMin, safeMax) = normalizeBounds(minLen, maxLen)
        val asciiDigitsPreserved = convertEasternDigitsPreservingText(lineText)
        val masked = maskNonVoucherPatterns(asciiDigitsPreserved)
        val repaired = repairMixedDigitTokens(masked)
        val joined = repaired.replace(DIGIT_SEPARATOR_REGEX, "")
        val tokenRegex = Regex("""\b\d{$safeMin,$safeMax}\b""")

        return tokenRegex.findAll(joined)
            .map { it.value }
            .filter { isValidPin(it, safeMin, safeMax) }
            .toList()
    }

    private fun maskNonVoucherPatterns(text: String): String {
        var result = IPV4_CANDIDATE_REGEX.replace(text) { match ->
            val octets = match.value.split('.')
            val isValidIpv4 = octets.size == 4 && octets.all { part ->
                val value = part.toIntOrNull()
                value != null && value in 0..255 && (part.length == 1 || !part.startsWith('0'))
            }
            if (isValidIpv4) " " else match.value
        }

        result = DATE_CANDIDATE_REGEX.replace(result) { match ->
            val parts = match.value.split('/', '-').mapNotNull { it.toIntOrNull() }
            val isCalendarDate = parts.size == 3 && isPlausibleDateParts(parts)
            if (isCalendarDate) " " else match.value
        }

        result = TIME_CANDIDATE_REGEX.replace(result) { match ->
            val parts = match.value.split(':').mapNotNull { it.toIntOrNull() }
            val isTime = parts.size in 2..3 && parts[0] in 0..23 && parts[1] in 0..59 &&
                (parts.size < 3 || parts[2] in 0..59)
            if (isTime) " " else match.value
        }

        return UNIT_DECIMAL_REGEX.replace(result, " ")
    }

    private fun isPlausibleDateParts(parts: List<Int>): Boolean {
        val (first, second, third) = parts
        val hasYearFirst = first in 2020..2035 && second in 1..12 && third in 1..31
        val hasYearLast = third in 2020..2035 &&
            ((first in 1..31 && second in 1..12) || (first in 1..12 && second in 1..31))
        val hasShortYearLast = third in 20..35 && first in 1..31 && second in 1..12
        return hasYearFirst || hasYearLast || hasShortYearLast
    }

    private fun repairMixedDigitTokens(text: String): String {
        return ALNUM_TOKEN_REGEX.replace(text) { match ->
            val token = match.value
            val digitCount = token.count { it in '0'..'9' }
            if (digitCount == token.length) {
                return@replace token
            }
            val isDigitDominantConfusable = digitCount >= 2 &&
                (digitCount.toFloat() / token.length) >= 0.5f &&
                token.all { it in '0'..'9' || it in OCR_CONFUSABLE_CHARS }

            if (!isDigitDominantConfusable) {
                return@replace token
            }

            buildString(token.length) {
                for (ch in token) {
                    when (ch) {
                        'O', 'o' -> append('0')
                        'I', 'l', '|' -> append('1')
                        'S', 's' -> append('5')
                        'B' -> append('8')
                        else -> append(ch)
                    }
                }
            }
        }
    }
}

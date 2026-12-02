package com.abdulaziz.netpass.domain

object VoucherValidator {

    const val MIN_ALLOWED_LENGTH = 4
    const val MAX_ALLOWED_LENGTH = 20

    fun normalizeBounds(minLen: Int, maxLen: Int): Pair<Int, Int> {
        val safeMin = minLen.coerceIn(MIN_ALLOWED_LENGTH, MAX_ALLOWED_LENGTH)
        val safeMax = maxLen.coerceIn(safeMin, MAX_ALLOWED_LENGTH)
        return safeMin to safeMax
    }

    fun normalizeToAsciiDigits(input: String): String =
        OcrTextSanitizer.normalizeToAsciiDigits(input)

    fun convertEasternDigitsPreservingText(input: String): String =
        OcrTextSanitizer.convertEasternDigitsPreservingText(input)

    fun formatPinForSpeech(pin: String, isArabic: Boolean = true): String {
        val clean = normalizeToAsciiDigits(pin)
        if (clean.isEmpty()) return pin
        val sep = if (isArabic) "، " else ", "
        return clean.toCharArray().joinToString(sep)
    }

    fun isLikelyDenomination(digits: String): Boolean =
        VoucherPatternFilter.isLikelyDenomination(digits)

    fun isLikelyPhone(digits: String): Boolean =
        VoucherPatternFilter.isLikelyPhone(digits)

    fun isLikelySerialToken(lineText: String, candidate: String): Boolean =
        VoucherPatternFilter.isLikelySerialToken(lineText, candidate)

    fun isValidPin(
        digits: String,
        minLen: Int = MIN_ALLOWED_LENGTH,
        maxLen: Int = 16
    ): Boolean = VoucherPatternFilter.isValidPin(digits, minLen, maxLen)

    fun evaluateCandidateScore(
        candidate: String,
        lineText: String,
        blockText: String,
        lineHeight: Int,
        isCenteredX: Boolean,
        isCenteredY: Boolean
    ): Int = VoucherCandidateExtractor.evaluateCandidateScore(
        candidate = candidate,
        lineText = lineText,
        blockText = blockText,
        lineHeight = lineHeight,
        isCenteredX = isCenteredX,
        isCenteredY = isCenteredY
    )

    fun extractCandidatesFromLine(
        lineText: String,
        minLen: Int = MIN_ALLOWED_LENGTH,
        maxLen: Int = 16
    ): List<String> = VoucherCandidateExtractor.extractCandidatesFromLine(lineText, minLen, maxLen)

    fun extractCandidatesFromSegments(
        lineText: String,
        elements: List<ElementSegment>,
        lineHeight: Int,
        minLen: Int = MIN_ALLOWED_LENGTH,
        maxLen: Int = 16
    ): List<String> = VoucherCandidateExtractor.extractCandidatesFromSegments(
        lineText = lineText,
        elements = elements,
        lineHeight = lineHeight,
        minLen = minLen,
        maxLen = maxLen
    )
}

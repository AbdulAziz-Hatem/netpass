package com.abdulaziz.netpass.domain

import java.util.Locale

object VoucherValidator {

    const val MIN_ALLOWED_LENGTH = 4
    const val MAX_ALLOWED_LENGTH = 20

    private val DIGIT_SEPARATOR_REGEX = Regex("""(?<=\d)[\s\-_:.]+(?=\d)""")
    private val HARD_SEPARATOR_REGEX = Regex("""[-_:.]""")
    private val CHUNK_RUN_BOUNDED_REGEX = Regex("""(?<![A-Za-z0-9])\d+(?:[\s\-_:.]+\d+)*(?![A-Za-z0-9])""")
    private val CHUNK_OR_SEP_REGEX = Regex("""\d+|[\s\-_:.]+""")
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

    private val LEADING_BORDER_REGEX = Regex("""(?<![A-Za-z0-9])[|\[\]]+(?=[A-Za-z0-9])""")
    private val TRAILING_BORDER_REGEX = Regex("""(?<=[A-Za-z0-9])[|\[\]]+(?![A-Za-z0-9])""")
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
        "50", "100", "150", "200", "250", "300", "350", "400", "500", "600",
        "700", "750", "800", "1000", "1200", "1500", "2000", "2500", "3000",
        "4000", "5000", "10000"
    )

    private data class DigitGroup(
        val digits: String,
        val hadHardJoin: Boolean
    )

    private sealed class SegmentPiece {
        data class DigitRun(
            val digits: String,
            val box: ElementSegment,
            val hadHardJoin: Boolean,
            val leadingHardSep: Boolean,
            val trailingHardSep: Boolean,
            val leadingBreak: Boolean,
            val trailingBreak: Boolean
        ) : SegmentPiece()

        data class HardSep(val box: ElementSegment) : SegmentPiece()
        data object Break : SegmentPiece()
    }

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

    fun isLikelyDenomination(digits: String): Boolean {
        val normalized = convertEasternDigitsPreservingText(digits).trim()
        return normalized in ROUND_DENOMINATIONS
    }

    fun isLikelyPhone(digits: String): Boolean {
        return YEMEN_MOBILE_REGEX.matches(digits) ||
            YEMEN_LANDLINE_REGEX.matches(digits) ||
            INTL_PHONE_REGEX.matches(digits)
    }

    fun isLikelySerialToken(lineText: String, candidate: String): Boolean {
        val cleanCandidate = normalizeToAsciiDigits(candidate)
        if (cleanCandidate.isEmpty()) return false
        if (cleanCandidate.length <= 6 && cleanCandidate.startsWith("00")) return true

        val normalizedLine = convertEasternDigitsPreservingText(lineText)
        val repairedLine = repairMixedDigitTokens(stripBorderArtifacts(normalizedLine))
        return hasSerialMatch(normalizedLine, cleanCandidate) ||
            (repairedLine != normalizedLine && hasSerialMatch(repairedLine, cleanCandidate))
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
        if (isLikelyPhone(digits)) return false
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

        if (candidate.startsWith("0000") || isLikelySerialToken(lineText, candidate)) {
            return -999
        }

        var score = 100

        if (isLikelyPhone(candidate)) {
            score -= 150
        }

        if (candidate.startsWith("000")) {
            score -= 160
        }

        if (ROUND_DENOMINATIONS.contains(candidate)) {
            score -= 260
        }

        val lowerLine = lineText.lowercase(Locale.ROOT)
        val lowerBlock = blockText.lowercase(Locale.ROOT)

        val hasNegativeLineKeyword = NEGATIVE_CONTEXT_KEYWORDS.any { lowerLine.contains(it) }
        when {
            hasNegativeLineKeyword -> score -= 120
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
            7 -> score += 38
            8, 16 -> score += 35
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
        val masked = maskNonVoucherPatternsPreservingLength(asciiDigitsPreserved)
        val borderStripped = stripBorderArtifacts(masked)
        val repaired = repairMixedDigitTokens(borderStripped)

        return extractCandidatesFromRepairedText(repaired)
            .filter { isValidPin(it, safeMin, safeMax) && !isLikelySerialToken(lineText, it) }
    }

    fun extractCandidatesFromSegments(
        lineText: String,
        elements: List<ElementSegment>,
        lineHeight: Int,
        minLen: Int = MIN_ALLOWED_LENGTH,
        maxLen: Int = 16
    ): List<String> {
        val (safeMin, safeMax) = normalizeBounds(minLen, maxLen)
        if (elements.isEmpty()) {
            return extractCandidatesFromLine(lineText, safeMin, safeMax)
        }

        val asciiLine = convertEasternDigitsPreservingText(lineText)
        val maskedLine = maskNonVoucherPatternsPreservingLength(asciiLine)
        val pieces = mutableListOf<SegmentPiece>()
        var cursor = 0
        var prevMatchedEnd = -1

        for (element in elements) {
            val elAscii = convertEasternDigitsPreservingText(element.text)
            val forwardIdx = if (elAscii.isNotEmpty()) asciiLine.indexOf(elAscii, cursor) else -1

            val effectiveText: String
            if (forwardIdx >= 0) {
                if (prevMatchedEnd >= 0 && forwardIdx > prevMatchedEnd) {
                    val between = maskedLine.substring(prevMatchedEnd, forwardIdx)
                    emitBetweenPiece(between, element, pieces)
                }
                val slice = maskedLine.substring(forwardIdx, forwardIdx + elAscii.length)
                cursor = forwardIdx + elAscii.length
                prevMatchedEnd = cursor
                if (slice.isBlank()) {
                    pieces.add(SegmentPiece.Break)
                    continue
                }
                effectiveText = slice
            } else {
                prevMatchedEnd = -1
                val anyIdx = if (elAscii.isNotEmpty()) asciiLine.indexOf(elAscii) else -1
                if (anyIdx >= 0 && maskedLine.substring(anyIdx, anyIdx + elAscii.length).isBlank()) {
                    pieces.add(SegmentPiece.Break)
                    continue
                }
                effectiveText = maskNonVoucherPatternsPreservingLength(elAscii)
                if (effectiveText.isBlank()) {
                    pieces.add(SegmentPiece.Break)
                    continue
                }
            }

            val cleaned = repairMixedDigitTokens(stripBorderArtifacts(effectiveText))
            appendElementPieces(cleaned, element, pieces)
        }

        return mergeSegmentPieces(pieces, lineHeight)
            .filter { isValidPin(it, safeMin, safeMax) && !isLikelySerialToken(lineText, it) }
    }

    private fun emitBetweenPiece(
        between: String,
        anchorBox: ElementSegment,
        pieces: MutableList<SegmentPiece>
    ) {
        if (between.isBlank()) return
        val hasBreakChar = between.any { it == '/' || it == '|' || it.isLetterOrDigit() }
        if (hasBreakChar) {
            pieces.add(SegmentPiece.Break)
        } else if (HARD_SEPARATOR_REGEX.containsMatchIn(between)) {
            pieces.add(SegmentPiece.HardSep(anchorBox))
        }
    }

    private fun appendElementPieces(
        cleaned: String,
        element: ElementSegment,
        pieces: MutableList<SegmentPiece>
    ) {
        if (!cleaned.any { it in '0'..'9' }) {
            val trimmed = cleaned.trim()
            if (trimmed.isNotEmpty() && trimmed.all { it == '-' || it == '_' || it == '.' || it == ':' }) {
                pieces.add(SegmentPiece.HardSep(element))
            } else {
                pieces.add(SegmentPiece.Break)
            }
            return
        }

        val matches = CHUNK_RUN_BOUNDED_REGEX.findAll(cleaned).toList()
        if (matches.isEmpty()) {
            pieces.add(SegmentPiece.Break)
            return
        }

        if (matches.size == 1) {
            val match = matches[0]
            val prefix = cleaned.substring(0, match.range.first)
            val suffix = cleaned.substring(match.range.last + 1)
            val leadingBreak = prefix.any { it == '/' || it == '|' || it.isLetterOrDigit() }
            val leadingHardSep = !leadingBreak && HARD_SEPARATOR_REGEX.containsMatchIn(prefix)
            val trailingBreak = suffix.any { it == '/' || it == '|' || it.isLetterOrDigit() }
            val trailingHardSep = !trailingBreak && HARD_SEPARATOR_REGEX.containsMatchIn(suffix)

            val groups = extractDigitGroupsFromRun(match.value)
            if (groups.size == 1) {
                pieces.add(
                    SegmentPiece.DigitRun(
                        digits = groups[0].digits,
                        box = element,
                        hadHardJoin = groups[0].hadHardJoin,
                        leadingHardSep = leadingHardSep,
                        trailingHardSep = trailingHardSep,
                        leadingBreak = leadingBreak,
                        trailingBreak = trailingBreak
                    )
                )
            } else {
                if (leadingBreak) pieces.add(SegmentPiece.Break)
                for (candidate in coalesceDigitGroups(groups)) {
                    pieces.add(
                        SegmentPiece.DigitRun(
                            digits = candidate,
                            box = element,
                            hadHardJoin = true,
                            leadingHardSep = false,
                            trailingHardSep = false,
                            leadingBreak = true,
                            trailingBreak = true
                        )
                    )
                }
                if (trailingBreak) pieces.add(SegmentPiece.Break)
            }
            return
        }

        pieces.add(SegmentPiece.Break)
        for (match in matches) {
            for (candidate in coalesceDigitGroups(extractDigitGroupsFromRun(match.value))) {
                pieces.add(
                    SegmentPiece.DigitRun(
                        digits = candidate,
                        box = element,
                        hadHardJoin = true,
                        leadingHardSep = false,
                        trailingHardSep = false,
                        leadingBreak = true,
                        trailingBreak = true
                    )
                )
            }
            pieces.add(SegmentPiece.Break)
        }
    }

    private fun mergeSegmentPieces(
        pieces: List<SegmentPiece>,
        lineHeight: Int
    ): List<String> {
        val result = mutableListOf<String>()
        val maxWhitespaceGap = 1.6f * lineHeight.coerceAtLeast(10)

        var idx = 0
        while (idx < pieces.size) {
            val piece = pieces[idx] as? SegmentPiece.DigitRun
            if (piece == null) {
                idx++
                continue
            }

            // First coalesce any compatible hard-separated adjacent DigitRuns
            val hardMergedDigits = StringBuilder(piece.digits)
            var currentRun: SegmentPiece.DigitRun = piece
            var mergedWithHard = piece.hadHardJoin

            var scanIdx = idx + 1
            while (scanIdx < pieces.size) {
                var sawHardSep = false
                var sawBreak = false
                var nextRunIdx = scanIdx
                while (nextRunIdx < pieces.size && pieces[nextRunIdx] !is SegmentPiece.DigitRun) {
                    when (pieces[nextRunIdx]) {
                        is SegmentPiece.HardSep -> sawHardSep = true
                        is SegmentPiece.Break -> sawBreak = true
                        is SegmentPiece.DigitRun -> Unit
                    }
                    nextRunIdx++
                }
                if (nextRunIdx >= pieces.size) break
                val nextRun = pieces[nextRunIdx] as SegmentPiece.DigitRun
                if (sawBreak || currentRun.trailingBreak || nextRun.leadingBreak) break

                val hasHardLink = currentRun.trailingHardSep || nextRun.leadingHardSep || sawHardSep
                if (!hasHardLink) break

                if (!areSegmentsGeometricallyCompatible(currentRun.box, nextRun.box, maxWhitespaceGap * 2.5f)) {
                    break
                }
                if (currentRun.digits.length == 1 && nextRun.digits.length >= 6 &&
                    horizontalGapBetween(currentRun.box, nextRun.box) > 0
                ) {
                    break
                }

                hardMergedDigits.append(nextRun.digits)
                currentRun = nextRun
                mergedWithHard = true
                scanIdx = nextRunIdx + 1
            }

            if (mergedWithHard || currentRun !== piece) {
                result.add(hardMergedDigits.toString())
                idx = scanIdx
                continue
            }

            // Try building a whitespace-separated balanced run starting at idx
            val spaceRun = mutableListOf(piece)
            var lastBox = piece.box
            var lastRun: SegmentPiece.DigitRun = piece
            var nextSearchIdx = idx + 1

            while (nextSearchIdx < pieces.size) {
                var sawInterrupt = false
                var nextRunIdx = nextSearchIdx
                while (nextRunIdx < pieces.size && pieces[nextRunIdx] !is SegmentPiece.DigitRun) {
                    when (pieces[nextRunIdx]) {
                        is SegmentPiece.HardSep, is SegmentPiece.Break -> sawInterrupt = true
                        is SegmentPiece.DigitRun -> Unit
                    }
                    nextRunIdx++
                }
                if (sawInterrupt || nextRunIdx >= pieces.size) break
                val candidateNext = pieces[nextRunIdx] as SegmentPiece.DigitRun
                val followedByHardSep = pieces.getOrNull(nextRunIdx + 1) is SegmentPiece.HardSep
                if (lastRun.trailingBreak || lastRun.trailingHardSep ||
                    candidateNext.leadingBreak || candidateNext.leadingHardSep ||
                    candidateNext.trailingHardSep || followedByHardSep ||
                    candidateNext.hadHardJoin
                ) {
                    break
                }
                if (!isSpaceChunkEligible(lastRun.digits) || !isSpaceChunkEligible(candidateNext.digits)) {
                    break
                }
                if (!areSegmentsGeometricallyCompatible(lastBox, candidateNext.box, maxWhitespaceGap)) {
                    break
                }

                spaceRun.add(candidateNext)
                lastBox = candidateNext.box
                lastRun = candidateNext
                nextSearchIdx = nextRunIdx + 1
            }

            if (spaceRun.size >= 2) {
                val mergedSpaceGroups = coalesceBalancedSpaceRun(spaceRun.map { it.digits })
                result.addAll(mergedSpaceGroups)
                idx = nextSearchIdx
            } else {
                result.add(piece.digits)
                idx++
            }
        }

        return result
    }

    private fun areSegmentsGeometricallyCompatible(
        prev: ElementSegment,
        next: ElementSegment,
        maxGap: Float
    ): Boolean {
        val prevH = (prev.bottom - prev.top).coerceAtLeast(1)
        val nextH = (next.bottom - next.top).coerceAtLeast(1)
        val minH = minOf(prevH, nextH)
        val maxH = maxOf(prevH, nextH)
        if (minH.toFloat() / maxH.toFloat() < 0.65f) return false

        val gap = horizontalGapBetween(prev, next)
        return gap <= maxGap
    }

    private fun horizontalGapBetween(prev: ElementSegment, next: ElementSegment): Int {
        val prevCenterX = (prev.left + prev.right) / 2f
        val nextCenterX = (next.left + next.right) / 2f
        return if (nextCenterX >= prevCenterX) {
            next.left - prev.right
        } else {
            prev.left - next.right
        }
    }

    private fun extractCandidatesFromRepairedText(repaired: String): List<String> {
        val results = mutableListOf<String>()
        for (match in CHUNK_RUN_BOUNDED_REGEX.findAll(repaired)) {
            val groups = extractDigitGroupsFromRun(match.value)
            results.addAll(coalesceDigitGroups(groups))
        }
        return results
    }

    private fun extractDigitGroupsFromRun(runText: String): List<DigitGroup> {
        val tokens = CHUNK_OR_SEP_REGEX.findAll(runText).map { it.value }.toList()
        if (tokens.isEmpty()) return emptyList()
        if (tokens.size == 1) return listOf(DigitGroup(tokens[0], hadHardJoin = false))

        var allHardJoinable = true
        var idxCheck = 1
        while (idxCheck + 1 < tokens.size) {
            val sep = tokens[idxCheck]
            val prevLen = tokens[idxCheck - 1].length
            val nextLen = tokens[idxCheck + 1].length
            val isListPrefix = sep.any { it.isWhitespace() } && prevLen == 1 && nextLen >= 6
            if (!HARD_SEPARATOR_REGEX.containsMatchIn(sep) || isListPrefix) {
                allHardJoinable = false
                break
            }
            idxCheck += 2
        }
        if (allHardJoinable) {
            return listOf(DigitGroup(runText.replace(DIGIT_SEPARATOR_REGEX, ""), hadHardJoin = true))
        }

        val groups = mutableListOf<DigitGroup>()
        var currentDigits = StringBuilder(tokens[0])
        var currentHardJoined = false

        var i = 1
        while (i + 1 < tokens.size) {
            val sep = tokens[i]
            val nextDigits = tokens[i + 1]
            val isHardSep = HARD_SEPARATOR_REGEX.containsMatchIn(sep)
            val isListPrefix = sep.any { it.isWhitespace() } &&
                currentDigits.length == 1 &&
                nextDigits.length >= 6

            if (isHardSep && !isListPrefix) {
                currentDigits.append(nextDigits)
                currentHardJoined = true
            } else {
                groups.add(DigitGroup(currentDigits.toString(), currentHardJoined))
                currentDigits = StringBuilder(nextDigits)
                currentHardJoined = false
            }
            i += 2
        }
        groups.add(DigitGroup(currentDigits.toString(), currentHardJoined))
        return groups
    }

    private fun coalesceDigitGroups(groups: List<DigitGroup>): List<String> {
        if (groups.isEmpty()) return emptyList()
        if (groups.size == 1) return listOf(groups[0].digits)

        val result = mutableListOf<String>()
        var i = 0
        while (i < groups.size) {
            val g = groups[i]
            if (g.hadHardJoin || !isSpaceChunkEligible(g.digits)) {
                result.add(g.digits)
                i++
                continue
            }

            val run = mutableListOf(g.digits)
            var j = i + 1
            while (j < groups.size) {
                val next = groups[j]
                if (next.hadHardJoin || !isSpaceChunkEligible(next.digits)) break
                run.add(next.digits)
                j++
            }

            if (run.size >= 2) {
                result.addAll(coalesceBalancedSpaceRun(run))
            } else {
                result.add(g.digits)
            }
            i = j
        }
        return result
    }

    private fun isSpaceChunkEligible(digits: String): Boolean {
        return digits.length in 2..5 &&
            !isLikelyDenomination(digits) &&
            !CALENDAR_YEAR_REGEX.matches(digits)
    }

    private fun coalesceBalancedSpaceRun(run: List<String>): List<String> {
        if (run.size < 2) return run
        val result = mutableListOf<String>()
        var start = 0
        while (start < run.size) {
            val remaining = run.subList(start, run.size)
            if (remaining.size < 2) {
                result.addAll(remaining)
                break
            }
            val maxLen = remaining.maxOf { it.length }
            val minLen = remaining.minOf { it.length }
            val firstTooShort = remaining[0].length < maxLen - 1
            if (firstTooShort) {
                result.add(remaining[0])
                start++
                continue
            }
            val balanced = (maxLen - minLen) <= 2 &&
                !(remaining.size == 2 && remaining[0].length < remaining[1].length &&
                    (remaining[1].length - remaining[0].length) > 1)
            if (balanced) {
                result.add(remaining.joinToString(""))
                break
            } else {
                result.add(remaining[0])
                start++
            }
        }
        return result
    }

    private fun maskNonVoucherPatternsPreservingLength(text: String): String {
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

    private fun stripBorderArtifacts(text: String): String {
        val noLeading = LEADING_BORDER_REGEX.replace(text, "")
        return TRAILING_BORDER_REGEX.replace(noLeading, "")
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

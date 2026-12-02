package com.abdulaziz.netpass.domain

import java.util.Locale

internal object VoucherCandidateExtractor {

    private val DIGIT_SEPARATOR_REGEX = Regex("""(?<=\d)[\s\-_:.]+(?=\d)""")
    private val HARD_SEPARATOR_REGEX = Regex("""[-_:.]""")
    private val CHUNK_RUN_BOUNDED_REGEX = Regex("""(?<![A-Za-z0-9])\d+(?:[\s\-_:.]+\d+)*(?![A-Za-z0-9])""")
    private val CHUNK_OR_SEP_REGEX = Regex("""\d+|[\s\-_:.]+""")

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

    fun evaluateCandidateScore(
        candidate: String,
        lineText: String,
        blockText: String,
        lineHeight: Int,
        isCenteredX: Boolean,
        isCenteredY: Boolean
    ): Int {
        if (VoucherPatternFilter.isCalendarYear(candidate)) {
            return -999
        }

        if (candidate.all { it == candidate[0] }) {
            return -999
        }

        if (candidate.startsWith("0000") || VoucherPatternFilter.isLikelySerialToken(lineText, candidate)) {
            return -999
        }

        var score = 100

        if (VoucherPatternFilter.isLikelyPhone(candidate)) {
            score -= 150
        }

        if (candidate.startsWith("000")) {
            score -= 160
        }

        if (VoucherPatternFilter.ROUND_DENOMINATIONS.contains(candidate)) {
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
        minLen: Int,
        maxLen: Int
    ): List<String> {
        val (safeMin, safeMax) = VoucherValidator.normalizeBounds(minLen, maxLen)
        val asciiDigitsPreserved = OcrTextSanitizer.convertEasternDigitsPreservingText(lineText)
        val masked = VoucherPatternFilter.maskNonVoucherPatternsPreservingLength(asciiDigitsPreserved)
        val borderStripped = OcrTextSanitizer.stripBorderArtifacts(masked)
        val repaired = OcrTextSanitizer.repairMixedDigitTokens(borderStripped)

        return extractCandidatesFromRepairedText(repaired)
            .filter {
                VoucherPatternFilter.isValidPin(it, safeMin, safeMax) &&
                    !VoucherPatternFilter.isLikelySerialToken(lineText, it)
            }
    }

    fun extractCandidatesFromSegments(
        lineText: String,
        elements: List<ElementSegment>,
        lineHeight: Int,
        minLen: Int,
        maxLen: Int
    ): List<String> {
        val (safeMin, safeMax) = VoucherValidator.normalizeBounds(minLen, maxLen)
        if (elements.isEmpty()) {
            return extractCandidatesFromLine(lineText, safeMin, safeMax)
        }

        val asciiLine = OcrTextSanitizer.convertEasternDigitsPreservingText(lineText)
        val maskedLine = VoucherPatternFilter.maskNonVoucherPatternsPreservingLength(asciiLine)
        val pieces = mutableListOf<SegmentPiece>()
        var cursor = 0
        var prevMatchedEnd = -1

        for (element in elements) {
            val elAscii = OcrTextSanitizer.convertEasternDigitsPreservingText(element.text)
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
                effectiveText = VoucherPatternFilter.maskNonVoucherPatternsPreservingLength(elAscii)
                if (effectiveText.isBlank()) {
                    pieces.add(SegmentPiece.Break)
                    continue
                }
            }

            val cleaned = OcrTextSanitizer.repairMixedDigitTokens(
                OcrTextSanitizer.stripBorderArtifacts(effectiveText)
            )
            appendElementPieces(cleaned, element, pieces)
        }

        return mergeSegmentPieces(pieces, lineHeight)
            .filter {
                VoucherPatternFilter.isValidPin(it, safeMin, safeMax) &&
                    !VoucherPatternFilter.isLikelySerialToken(lineText, it)
            }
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
            !VoucherPatternFilter.isLikelyDenomination(digits) &&
            !VoucherPatternFilter.isCalendarYear(digits)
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
}

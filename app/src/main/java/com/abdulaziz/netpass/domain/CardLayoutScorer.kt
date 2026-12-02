package com.abdulaziz.netpass.domain

import kotlin.math.abs

data class CardBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2
}

data class ElementSegment(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)

data class ObservedLine(
    val text: String,
    val blockText: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val elements: List<ElementSegment> = emptyList(),
    val localBgLuma: Int = 128,
    val localContrastDelta: Int = 0
)

data class CardScoredCandidate(
    val pin: String,
    val box: CardBox,
    val score: Int,
    val isEdgeClipped: Boolean
)

data class CardScanEvaluation(
    val bestCandidate: CardScoredCandidate?,
    val fallbackAnchor: CardBox?,
    val hasClippedHeroCandidate: Boolean
)

object CardLayoutScorer {

    private const val EDGE_CLIP_RATIO = 0.035f
    private const val BAND_GAP_RATIO = 0.15f
    private const val OUTER_BAND_GAP_RATIO = 0.08f
    private const val OUTER_TOP_BAND_RATIO = 0.16f
    private const val OUTER_BOTTOM_BAND_RATIO = 0.84f
    private const val HERO_HEIGHT_RATIO = 0.85f

    private data class EvaluatedCandidate(
        val candidate: CardScoredCandidate,
        val lineIndex: Int,
        val lineHeight: Int,
        val isOuterNeighbor: Boolean
    )

    private data class ClippedHeroSignal(
        val box: CardBox,
        val score: Int,
        val lineHeight: Int
    )

    fun scoreFrame(
        lines: List<ObservedLine>,
        frameWidth: Int,
        frameHeight: Int,
        minLen: Int,
        maxLen: Int
    ): CardScanEvaluation {
        if (lines.isEmpty()) {
            return CardScanEvaluation(
                bestCandidate = null,
                fallbackAnchor = null,
                hasClippedHeroCandidate = false
            )
        }

        val (safeMin, safeMax) = VoucherValidator.normalizeBounds(minLen, maxLen)
        val effectiveFrameHeight = if (frameHeight > 0) {
            frameHeight
        } else {
            (lines.maxOfOrNull { it.bottom } ?: 0).coerceAtLeast(1)
        }
        val effectiveFrameWidth = if (frameWidth > 0) {
            frameWidth
        } else {
            (lines.maxOfOrNull { it.right } ?: 0).coerceAtLeast(1)
        }

        val targetClusterIndices = selectCentralClusterIndices(lines, effectiveFrameHeight)
        val targetLines = targetClusterIndices.map { lines[it] }
        val cardBounds = computeBounds(targetLines)

        val wideCandidatesByLine = ArrayList<List<String>>(lines.size)
        val extractedByLine = HashMap<Int, List<String>>(lines.size)
        val targetPinVerticalCenters = HashMap<String, MutableList<Int>>()
        var hasBrightCandidateInCluster = false

        for (index in lines.indices) {
            val line = lines[index]
            val lineHeight = (line.bottom - line.top).coerceAtLeast(0)
            val wideCandidates = VoucherValidator.extractCandidatesFromSegments(
                lineText = line.text,
                elements = line.elements,
                lineHeight = lineHeight,
                minLen = VoucherValidator.MIN_ALLOWED_LENGTH,
                maxLen = VoucherValidator.MAX_ALLOWED_LENGTH
            )
            wideCandidatesByLine.add(wideCandidates)
            val candidates = wideCandidates.filter { it.length in safeMin..safeMax }
            extractedByLine[index] = candidates

            if (index in targetClusterIndices) {
                val centerY = line.top + lineHeight / 2
                for (candidate in candidates) {
                    targetPinVerticalCenters.getOrPut(candidate) { mutableListOf() }.add(centerY)
                    if (line.localContrastDelta > 0 &&
                        line.localBgLuma >= 175 &&
                        line.localContrastDelta >= 65 &&
                        candidate.length >= 7
                    ) {
                        hasBrightCandidateInCluster = true
                    }
                }
            }
        }

        val maxHeroDigitHeight = computeMaxHeroDigitHeight(
            lines = lines,
            targetIndices = targetClusterIndices,
            wideCandidatesByLine = wideCandidatesByLine,
            frameWidth = frameWidth,
            minLen = safeMin,
            maxLen = safeMax
        )

        val duplicateConfirmedPins = targetPinVerticalCenters
            .filterValues { centers ->
                if (centers.size < 2) {
                    false
                } else {
                    val minY = centers.minOrNull() ?: 0
                    val maxY = centers.maxOrNull() ?: 0
                    (maxY - minY) >= 4
                }
            }
            .keys

        val evaluated = mutableListOf<EvaluatedCandidate>()
        var fallbackClippedHero: ClippedHeroSignal? = null

        for (index in lines.indices) {
            val line = lines[index]
            val lineHeight = (line.bottom - line.top).coerceAtLeast(0)
            val isOuterNeighbor = index !in targetClusterIndices
            val isEdgeClipped = isLineEdgeClipped(line, frameWidth)
            val lineBox = CardBox(line.left, line.top, line.right, line.bottom)
            val candidates = extractedByLine[index].orEmpty()

            if (!isOuterNeighbor && isEdgeClipped && maxHeroDigitHeight > 0 &&
                lineHeight >= HERO_HEIGHT_RATIO * maxHeroDigitHeight &&
                candidates.isEmpty() &&
                hasClippedHeroDigitFragment(line.text, wideCandidatesByLine[index])
            ) {
                val candidateClipped = ClippedHeroSignal(
                    box = lineBox,
                    score = 100 + lineHeight.coerceAtMost(50),
                    lineHeight = lineHeight
                )
                if (fallbackClippedHero == null || candidateClipped.lineHeight > fallbackClippedHero.lineHeight) {
                    fallbackClippedHero = candidateClipped
                }
            }

            if (candidates.isEmpty()) continue

            val isCenteredX = if (frameWidth > 0) {
                val lineCenterX = (line.left + line.right) / 2f
                abs(lineCenterX - effectiveFrameWidth / 2f) <= effectiveFrameWidth * 0.25f
            } else {
                false
            }
            val isCenteredY = if (frameHeight > 0) {
                val lineCenterY = (line.top + line.bottom) / 2f
                abs(lineCenterY - effectiveFrameHeight / 2f) <= effectiveFrameHeight * 0.25f
            } else {
                false
            }

            val heightRatio = if (maxHeroDigitHeight > 0) {
                lineHeight.toFloat() / maxHeroDigitHeight.toFloat()
            } else {
                1f
            }

            val lineCenterX = (line.left + line.right) / 2f
            val lineCenterY = (line.top + line.bottom) / 2f
            val relX = if (cardBounds.width > 0) {
                (lineCenterX - cardBounds.left) / cardBounds.width.toFloat()
            } else {
                0.5f
            }
            val relY = if (cardBounds.height > 0) {
                (lineCenterY - cardBounds.top) / cardBounds.height.toFloat()
            } else {
                0.5f
            }

            for (pin in candidates) {
                var score = VoucherValidator.evaluateCandidateScore(
                    candidate = pin,
                    lineText = line.text,
                    blockText = line.blockText,
                    lineHeight = lineHeight,
                    isCenteredX = isCenteredX,
                    isCenteredY = isCenteredY
                )

                if (maxHeroDigitHeight > 0) {
                    when {
                        heightRatio >= HERO_HEIGHT_RATIO -> score += 55
                        heightRatio < 0.55f -> score -= 170
                        heightRatio < 0.72f && pin.length <= 6 -> score -= 150
                    }
                }

                if (!isOuterNeighbor) {
                    if (relY >= 0.72f && heightRatio < 0.78f) {
                        score -= 130
                    }
                    if ((relX < 0.25f || relX > 0.75f) &&
                        (relY < 0.25f || relY > 0.78f) &&
                        pin.length <= 6
                    ) {
                        score -= 90
                    }
                    if (relX in 0.15f..0.88f && relY in 0.12f..0.76f) {
                        score += 45
                    }
                }

                if (line.localContrastDelta > 0) {
                    if (line.localBgLuma >= 175 && line.localContrastDelta >= 65 && pin.length >= 7) {
                        score += 55
                    } else if (line.localBgLuma < 145 && hasBrightCandidateInCluster) {
                        score -= 35
                    }
                }

                if (pin.startsWith("0000") || VoucherValidator.isLikelySerialToken(line.text, pin)) {
                    continue
                }

                if (!isOuterNeighbor && pin in duplicateConfirmedPins) {
                    score += 65
                }

                if (isOuterNeighbor) {
                    score -= 180
                }

                evaluated.add(
                    EvaluatedCandidate(
                        candidate = CardScoredCandidate(
                            pin = pin,
                            box = lineBox,
                            score = score,
                            isEdgeClipped = isEdgeClipped
                        ),
                        lineIndex = index,
                        lineHeight = lineHeight,
                        isOuterNeighbor = isOuterNeighbor
                    )
                )
            }
        }

        val bestUnclipped = evaluated
            .filter { !it.candidate.isEdgeClipped && it.candidate.score > 0 }
            .maxWithOrNull(
                compareBy<EvaluatedCandidate> { it.candidate.score }
                    .thenBy { it.lineHeight }
                    .thenBy { it.candidate.pin.length }
            )

        val clippedHeroCandidate = evaluated
            .filter {
                !it.isOuterNeighbor &&
                    it.candidate.isEdgeClipped &&
                    it.candidate.score > 0 &&
                    !VoucherValidator.isLikelyDenomination(it.candidate.pin) &&
                    !VoucherValidator.isLikelyPhone(it.candidate.pin) &&
                    !VoucherValidator.isLikelySerialToken(lines[it.lineIndex].text, it.candidate.pin)
            }
            .filter { clipped ->
                val isHeroSize = maxHeroDigitHeight > 0 &&
                    clipped.lineHeight >= HERO_HEIGHT_RATIO * maxHeroDigitHeight
                val beatsShortUnclipped = bestUnclipped != null &&
                    bestUnclipped.candidate.pin.length <= 6 &&
                    clipped.candidate.score > bestUnclipped.candidate.score
                isHeroSize || beatsShortUnclipped
            }
            .maxWithOrNull(
                compareBy<EvaluatedCandidate> { it.lineHeight }
                    .thenBy { it.candidate.score }
            )

        val shouldSuppressForClippedHero = when {
            clippedHeroCandidate != null -> {
                val unclippedRatio = if (bestUnclipped != null && maxHeroDigitHeight > 0) {
                    bestUnclipped.lineHeight.toFloat() / maxHeroDigitHeight.toFloat()
                } else {
                    0f
                }
                bestUnclipped == null ||
                    unclippedRatio < HERO_HEIGHT_RATIO ||
                    bestUnclipped.candidate.pin.length <= 6 ||
                    clippedHeroCandidate.candidate.score > bestUnclipped.candidate.score
            }
            fallbackClippedHero != null -> {
                val unclippedRatio = if (bestUnclipped != null && maxHeroDigitHeight > 0) {
                    bestUnclipped.lineHeight.toFloat() / maxHeroDigitHeight.toFloat()
                } else {
                    0f
                }
                bestUnclipped == null ||
                    unclippedRatio < HERO_HEIGHT_RATIO ||
                    bestUnclipped.candidate.pin.length <= 6
            }
            else -> false
        }

        if (shouldSuppressForClippedHero) {
            val clippedBox = clippedHeroCandidate?.candidate?.box ?: fallbackClippedHero?.box
            return CardScanEvaluation(
                bestCandidate = null,
                fallbackAnchor = clippedBox,
                hasClippedHeroCandidate = true
            )
        }

        if (bestUnclipped != null) {
            return CardScanEvaluation(
                bestCandidate = bestUnclipped.candidate,
                fallbackAnchor = bestUnclipped.candidate.box,
                hasClippedHeroCandidate = false
            )
        }

        val fallbackAnchor = findFallbackAnchorBox(
            lines = lines,
            targetIndices = targetClusterIndices,
            frameWidth = effectiveFrameWidth,
            frameHeight = effectiveFrameHeight,
            checkEdgeClip = frameWidth > 0
        )

        return CardScanEvaluation(
            bestCandidate = null,
            fallbackAnchor = fallbackAnchor,
            hasClippedHeroCandidate = false
        )
    }

    private fun selectCentralClusterIndices(
        lines: List<ObservedLine>,
        frameHeight: Int
    ): Set<Int> {
        if (lines.size <= 1) return lines.indices.toSet()

        val sortedIndices = lines.indices.sortedWith(
            compareBy<Int> { lines[it].top }.thenBy { lines[it].bottom }
        )

        val clusters = mutableListOf<MutableList<Int>>()
        var currentCluster = mutableListOf(sortedIndices[0])
        var clusterMaxBottom = lines[sortedIndices[0]].bottom

        for (i in 1 until sortedIndices.size) {
            val idx = sortedIndices[i]
            val line = lines[idx]
            val gap = line.top - clusterMaxBottom
            val isExtremeBandEdge = clusterMaxBottom < frameHeight * OUTER_TOP_BAND_RATIO ||
                line.top > frameHeight * OUTER_BOTTOM_BAND_RATIO
            val splitsBand = gap > frameHeight * BAND_GAP_RATIO ||
                (isExtremeBandEdge && gap > frameHeight * OUTER_BAND_GAP_RATIO)

            if (splitsBand) {
                clusters.add(currentCluster)
                currentCluster = mutableListOf(idx)
                clusterMaxBottom = line.bottom
            } else {
                currentCluster.add(idx)
                if (line.bottom > clusterMaxBottom) {
                    clusterMaxBottom = line.bottom
                }
            }
        }
        clusters.add(currentCluster)

        if (clusters.size == 1) {
            return clusters[0].toSet()
        }

        val frameCenterY = frameHeight / 2f
        val bestCluster = clusters.minWithOrNull(
            compareBy<List<Int>> { cluster ->
                val minTop = cluster.minOf { lines[it].top }.toFloat()
                val maxBottom = cluster.maxOf { lines[it].bottom }.toFloat()
                val distToInterval = when {
                    frameCenterY in minTop..maxBottom -> 0f
                    frameCenterY < minTop -> minTop - frameCenterY
                    else -> frameCenterY - maxBottom
                }
                val clusterCenterY = (minTop + maxBottom) / 2f
                distToInterval + 0.25f * abs(clusterCenterY - frameCenterY)
            }.thenByDescending { it.size }
        )

        return bestCluster?.toSet() ?: lines.indices.toSet()
    }

    private fun computeBounds(lines: List<ObservedLine>): CardBox {
        if (lines.isEmpty()) return CardBox(0, 0, 0, 0)
        return CardBox(
            left = lines.minOf { it.left },
            top = lines.minOf { it.top },
            right = lines.maxOf { it.right },
            bottom = lines.maxOf { it.bottom }
        )
    }

    private fun computeMaxHeroDigitHeight(
        lines: List<ObservedLine>,
        targetIndices: Set<Int>,
        wideCandidatesByLine: List<List<String>>,
        frameWidth: Int,
        minLen: Int,
        maxLen: Int
    ): Int {
        val requiredHeroLen = if (maxLen < 6) minLen else 6
        val scanMaxLen = maxOf(maxLen, VoucherValidator.MAX_ALLOWED_LENGTH)
        var maxHeight = 0

        for (index in targetIndices) {
            val line = lines[index]
            val lineHeight = (line.bottom - line.top).coerceAtLeast(0)
            if (lineHeight <= 0) continue

            val wideCandidates = wideCandidatesByLine[index]
            val hasFullHeroToken = wideCandidates.any { candidate ->
                candidate.length in requiredHeroLen..scanMaxLen &&
                    !VoucherValidator.isLikelyDenomination(candidate) &&
                    !VoucherValidator.isLikelySerialToken(line.text, candidate)
            }

            val hasHeroToken = hasFullHeroToken || (
                isLineEdgeClipped(line, frameWidth) &&
                    hasClippedHeroDigitFragment(line.text, wideCandidates)
                )

            if (hasHeroToken && lineHeight > maxHeight) {
                maxHeight = lineHeight
            }
        }

        return maxHeight
    }

    private fun hasClippedHeroDigitFragment(
        lineText: String,
        wideCandidates: List<String>
    ): Boolean {
        return wideCandidates.any { candidate ->
            !VoucherValidator.isLikelyDenomination(candidate) &&
                !VoucherValidator.isLikelySerialToken(lineText, candidate)
        }
    }

    private fun isLineEdgeClipped(line: ObservedLine, frameWidth: Int): Boolean {
        if (frameWidth <= 0) return false
        return line.left < (frameWidth * EDGE_CLIP_RATIO) ||
            line.right > (frameWidth * (1f - EDGE_CLIP_RATIO))
    }

    private fun findFallbackAnchorBox(
        lines: List<ObservedLine>,
        targetIndices: Set<Int>,
        frameWidth: Int,
        frameHeight: Int,
        checkEdgeClip: Boolean
    ): CardBox? {
        val candidatePool = if (targetIndices.isNotEmpty()) {
            targetIndices.map { lines[it] }
        } else {
            lines
        }
        val frameCenterX = frameWidth / 2f
        val frameCenterY = frameHeight / 2f

        fun distanceSqToCenter(line: ObservedLine): Float {
            val cx = (line.left + line.right) / 2f
            val cy = (line.top + line.bottom) / 2f
            val dx = cx - frameCenterX
            val dy = cy - frameCenterY
            return dx * dx + dy * dy
        }

        val digitLines = candidatePool.filter { line ->
            val digits = VoucherValidator.normalizeToAsciiDigits(line.text)
            digits.isNotEmpty()
        }
        if (digitLines.isEmpty()) return null

        val nonDenomUnclipped = digitLines.filter { line ->
            val unclipped = !checkEdgeClip || !isLineEdgeClipped(line, frameWidth)
            val digits = VoucherValidator.normalizeToAsciiDigits(line.text)
            unclipped && !VoucherValidator.isLikelyDenomination(digits)
        }
        val chosen = nonDenomUnclipped.minByOrNull { distanceSqToCenter(it) }
            ?: digitLines.filter { !checkEdgeClip || !isLineEdgeClipped(it, frameWidth) }
                .minByOrNull { distanceSqToCenter(it) }
            ?: digitLines.minByOrNull { distanceSqToCenter(it) }
            ?: return null

        return CardBox(chosen.left, chosen.top, chosen.right, chosen.bottom)
    }
}

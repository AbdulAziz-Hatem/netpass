package com.abdulaziz.netpass

import com.abdulaziz.netpass.domain.CardBox
import com.abdulaziz.netpass.domain.CardLayoutScorer
import com.abdulaziz.netpass.domain.ElementSegment
import com.abdulaziz.netpass.domain.ObservedLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardLayoutScorerTest {

    @Test
    fun realCardSimulation_selectsHeroTenDigitPinAndIgnoresBorderDateDenomAndSerial() {
        val lines = listOf(
            ObservedLine(
                text = "200",
                blockText = "200",
                left = 70,
                top = 40,
                right = 240,
                bottom = 140
            ),
            ObservedLine(
                text = "21/10/2026",
                blockText = "21/10/2026",
                left = 680,
                top = 50,
                right = 920,
                bottom = 90
            ),
            ObservedLine(
                text = "|2907941758",
                blockText = "|2907941758",
                left = 200,
                top = 220,
                right = 800,
                bottom = 300
            ),
            ObservedLine(
                text = "800 7",
                blockText = "800 7",
                left = 140,
                top = 350,
                right = 860,
                bottom = 395,
                elements = listOf(
                    ElementSegment("800", left = 140, top = 350, right = 250, bottom = 395),
                    ElementSegment("7", left = 770, top = 350, right = 860, bottom = 395)
                )
            ),
            ObservedLine(
                text = "407573",
                blockText = "407573",
                left = 660,
                top = 480,
                right = 860,
                bottom = 512
            )
        )

        val evaluation = CardLayoutScorer.scoreFrame(
            lines = lines,
            frameWidth = 1000,
            frameHeight = 600,
            minLen = 4,
            maxLen = 14
        )

        assertFalse(evaluation.hasClippedHeroCandidate)
        assertEquals("2907941758", evaluation.bestCandidate?.pin)
    }

    @Test
    fun clippedRealCard_suppressesSecondarySerialAndGuidesToClippedHeroBox() {
        val clippedHeroBox = CardBox(left = 580, top = 220, right = 990, bottom = 300)
        val lines = listOf(
            ObservedLine(
                text = "200",
                blockText = "200",
                left = 80,
                top = 50,
                right = 240,
                bottom = 135
            ),
            ObservedLine(
                text = "29079417",
                blockText = "29079417",
                left = clippedHeroBox.left,
                top = clippedHeroBox.top,
                right = clippedHeroBox.right,
                bottom = clippedHeroBox.bottom
            ),
            ObservedLine(
                text = "407573",
                blockText = "407573",
                left = 390,
                top = 460,
                right = 590,
                bottom = 490
            )
        )

        val evaluation = CardLayoutScorer.scoreFrame(
            lines = lines,
            frameWidth = 1000,
            frameHeight = 600,
            minLen = 4,
            maxLen = 14
        )

        assertNull(evaluation.bestCandidate)
        assertTrue(evaluation.hasClippedHeroCandidate)
        assertEquals(clippedHeroBox, evaluation.fallbackAnchor)
    }

    @Test
    fun crowdedCardWithDenominationSerialAndPhones_selectsSevenDigitPin() {
        val lines = listOf(
            ObservedLine(
                text = "1000",
                blockText = "1000",
                left = 90,
                top = 50,
                right = 280,
                bottom = 145
            ),
            ObservedLine(
                text = "#1042",
                blockText = "#1042",
                left = 720,
                top = 65,
                right = 880,
                bottom = 100
            ),
            ObservedLine(
                text = "8492017",
                blockText = "8492017",
                left = 260,
                top = 245,
                right = 740,
                bottom = 320
            ),
            ObservedLine(
                text = "771234567 / 731234567",
                blockText = "771234567 / 731234567",
                left = 200,
                top = 470,
                right = 800,
                bottom = 502,
                elements = listOf(
                    ElementSegment("771234567", left = 200, top = 470, right = 450, bottom = 502),
                    ElementSegment("/", left = 485, top = 470, right = 505, bottom = 502),
                    ElementSegment("731234567", left = 540, top = 470, right = 800, bottom = 502)
                )
            )
        )

        val evaluation = CardLayoutScorer.scoreFrame(
            lines = lines,
            frameWidth = 1000,
            frameHeight = 600,
            minLen = 4,
            maxLen = 14
        )

        assertFalse(evaluation.hasClippedHeroCandidate)
        assertEquals("8492017", evaluation.bestCandidate?.pin)
    }

    @Test
    fun randomTenDigitPinStartingWith77_beatsNineDigitFooterPhone() {
        val lines = listOf(
            ObservedLine(
                text = "7749201835",
                blockText = "7749201835",
                left = 230,
                top = 220,
                right = 770,
                bottom = 300
            ),
            ObservedLine(
                text = "771234567",
                blockText = "771234567",
                left = 340,
                top = 460,
                right = 660,
                bottom = 495
            )
        )

        val evaluation = CardLayoutScorer.scoreFrame(
            lines = lines,
            frameWidth = 1000,
            frameHeight = 600,
            minLen = 7,
            maxLen = 14
        )

        assertFalse(evaluation.hasClippedHeroCandidate)
        assertEquals("7749201835", evaluation.bestCandidate?.pin)
    }

    @Test
    fun uncutA4SheetWithThreeStackedCards_picksCenterCardPinAndIgnoresOuterCards() {
        val lines = listOf(
            // Top neighbor card
            ObservedLine(
                text = "شبكة الأمل",
                blockText = "شبكة الأمل\nPIN: 1122334455",
                left = 300,
                top = 40,
                right = 700,
                bottom = 90
            ),
            ObservedLine(
                text = "PIN: 1122334455",
                blockText = "شبكة الأمل\nPIN: 1122334455",
                left = 220,
                top = 110,
                right = 780,
                bottom = 190
            ),
            // Center target card
            ObservedLine(
                text = "شبكة الأمل",
                blockText = "شبكة الأمل\n9988776655",
                left = 300,
                top = 480,
                right = 700,
                bottom = 530
            ),
            ObservedLine(
                text = "9988776655",
                blockText = "شبكة الأمل\n9988776655",
                left = 220,
                top = 550,
                right = 780,
                bottom = 625
            ),
            // Bottom neighbor card
            ObservedLine(
                text = "شبكة الأمل",
                blockText = "شبكة الأمل\nPIN: 5544332211",
                left = 300,
                top = 940,
                right = 700,
                bottom = 990
            ),
            ObservedLine(
                text = "PIN: 5544332211",
                blockText = "شبكة الأمل\nPIN: 5544332211",
                left = 220,
                top = 1010,
                right = 780,
                bottom = 1090
            )
        )

        val evaluation = CardLayoutScorer.scoreFrame(
            lines = lines,
            frameWidth = 1000,
            frameHeight = 1200,
            minLen = 7,
            maxLen = 14
        )

        assertFalse(evaluation.hasClippedHeroCandidate)
        assertEquals("9988776655", evaluation.bestCandidate?.pin)
    }

    @Test
    fun whiteBoxContrastCue_breaksTieWhenHeightIsSimilar() {
        val lines = listOf(
            ObservedLine(
                text = "40757312",
                blockText = "40757312",
                left = 250,
                top = 180,
                right = 750,
                bottom = 245,
                localBgLuma = 120,
                localContrastDelta = 40
            ),
            ObservedLine(
                text = "84920175",
                blockText = "84920175",
                left = 250,
                top = 290,
                right = 750,
                bottom = 355,
                localBgLuma = 220,
                localContrastDelta = 90
            )
        )

        val evaluation = CardLayoutScorer.scoreFrame(
            lines = lines,
            frameWidth = 1000,
            frameHeight = 600,
            minLen = 7,
            maxLen = 14
        )

        assertFalse(evaluation.hasClippedHeroCandidate)
        assertEquals("84920175", evaluation.bestCandidate?.pin)
    }

    @Test
    fun duplicateUserEqualsPinConfirmation_boostsMatchingPinOverSingleLineNoise() {
        val lines = listOf(
            ObservedLine(
                text = "91283746",
                blockText = "91283746",
                left = 260,
                top = 160,
                right = 740,
                bottom = 225
            ),
            ObservedLine(
                text = "65432198",
                blockText = "65432198",
                left = 260,
                top = 260,
                right = 740,
                bottom = 325
            ),
            ObservedLine(
                text = "65432198",
                blockText = "65432198",
                left = 260,
                top = 345,
                right = 740,
                bottom = 410
            )
        )

        val evaluation = CardLayoutScorer.scoreFrame(
            lines = lines,
            frameWidth = 1000,
            frameHeight = 600,
            minLen = 7,
            maxLen = 14
        )

        assertFalse(evaluation.hasClippedHeroCandidate)
        assertEquals("65432198", evaluation.bestCandidate?.pin)
    }

    @Test
    fun centeredBarcodeAndSnTokens_areStrictlyDisqualifiedEvenAlone() {
        val lines = listOf(
            ObservedLine(
                text = "Barcode: 40757312",
                blockText = "Barcode: 40757312",
                left = 200,
                top = 220,
                right = 800,
                bottom = 300,
                localBgLuma = 220,
                localContrastDelta = 90
            ),
            ObservedLine(
                text = "SN: 99887766",
                blockText = "SN: 99887766",
                left = 220,
                top = 330,
                right = 780,
                bottom = 410
            )
        )

        val evaluation = CardLayoutScorer.scoreFrame(
            lines = lines,
            frameWidth = 1000,
            frameHeight = 600,
            minLen = 4,
            maxLen = 14
        )

        assertNull(evaluation.bestCandidate)
        assertFalse(evaluation.hasClippedHeroCandidate)
    }

    @Test
    fun edgeClippedPhoneNumber_doesNotSuppressCenteredUnclippedPin() {
        val lines = listOf(
            ObservedLine(
                text = "771234567",
                blockText = "771234567",
                left = 2,
                top = 150,
                right = 420,
                bottom = 250,
                localBgLuma = 220,
                localContrastDelta = 90
            ),
            ObservedLine(
                text = "91827364",
                blockText = "91827364",
                left = 260,
                top = 280,
                right = 740,
                bottom = 365,
                localBgLuma = 220,
                localContrastDelta = 90
            )
        )

        val evaluation = CardLayoutScorer.scoreFrame(
            lines = lines,
            frameWidth = 1000,
            frameHeight = 600,
            minLen = 7,
            maxLen = 14
        )

        assertFalse(evaluation.hasClippedHeroCandidate)
        assertEquals("91827364", evaluation.bestCandidate?.pin)
    }
}

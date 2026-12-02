package com.abdulaziz.netpass

import com.abdulaziz.netpass.domain.ElementSegment
import com.abdulaziz.netpass.domain.OcrTextSanitizer
import com.abdulaziz.netpass.domain.VoucherCandidateExtractor
import com.abdulaziz.netpass.domain.VoucherPatternFilter
import com.abdulaziz.netpass.domain.VoucherValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoucherValidationTest {

    @Test
    fun normalizeToAsciiDigits_convertsArabicAndPersianDigitsCorrectly() {
        assertEquals("1234567890", VoucherValidator.normalizeToAsciiDigits("١٢٣٤٥٦٧٨٩٠"))
        assertEquals("1234567890", VoucherValidator.normalizeToAsciiDigits("۱۲۳۴۵۶۷۸۹۰"))
    }

    @Test
    fun normalizeToAsciiDigits_preservesAsciiAndFiltersNonDigits() {
        assertEquals("9876543210", VoucherValidator.normalizeToAsciiDigits("9876543210"))
        assertEquals("1234", VoucherValidator.normalizeToAsciiDigits("PIN-١٢٣4-TEST"))
    }

    @Test
    fun normalizeBounds_clampsOutOfRangeAndInvertedBounds() {
        assertEquals(4 to 16, VoucherValidator.normalizeBounds(1, 16))
        assertEquals(12 to 12, VoucherValidator.normalizeBounds(12, 6))
        assertEquals(4 to 20, VoucherValidator.normalizeBounds(4, 99))
    }

    @Test
    fun formatPinForSpeech_formatsDigitByDigitWithSeparators() {
        assertEquals("4، 0، 1، 2", VoucherValidator.formatPinForSpeech("4012", isArabic = true))
        assertEquals("4, 0, 1, 2", VoucherValidator.formatPinForSpeech("٤٠١٢", isArabic = false))
    }

    @Test
    fun isValidPin_respectsDynamicMaxLenUpTo20() {
        val pin18 = "294817362514839201"
        assertTrue(VoucherValidator.isValidPin(pin18, minLen = 4, maxLen = 20))
        assertFalse(VoucherValidator.isValidPin(pin18, minLen = 4, maxLen = 16))
    }

    @Test
    fun isValidPin_rejectsPhoneNumbersAndServiceCodes() {
        assertFalse(VoucherValidator.isValidPin("771234567", minLen = 4, maxLen = 16))
        assertFalse(VoucherValidator.isValidPin("781234567", minLen = 4, maxLen = 16))
        assertFalse(VoucherValidator.isValidPin("967771234567", minLen = 4, maxLen = 16))
        assertFalse(VoucherValidator.isValidPin("00967771234567", minLen = 4, maxLen = 16))
        assertFalse(VoucherValidator.isValidPin("8001234", minLen = 4, maxLen = 16))
        assertTrue(VoucherValidator.isValidPin("98451236", minLen = 4, maxLen = 16))
    }

    @Test
    fun isValidPin_rejectsRepeatedDigitsAndSerialPrefixes() {
        assertFalse(VoucherValidator.isValidPin("00000000", minLen = 4, maxLen = 16))
        assertFalse(VoucherValidator.isValidPin("11111111", minLen = 4, maxLen = 16))
        assertFalse(VoucherValidator.isValidPin("0000123456", minLen = 4, maxLen = 16))
    }

    @Test
    fun extractCandidatesFromLine_fixesOcrMistakesAndJoinsGroups() {
        val candidates = VoucherValidator.extractCandidatesFromLine(
            lineText = "PIN: 4O12 - S8I9",
            minLen = 4,
            maxLen = 16
        )
        assertEquals(listOf("40125819"), candidates)
    }

    @Test
    fun extractCandidatesFromLine_doesNotCorruptEnglishWordsIntoFakePins() {
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("BOSS SOIL BILL LOSS", minLen = 4, maxLen = 16)
        )
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("100MB 4G WiFi", minLen = 4, maxLen = 16)
        )
    }

    @Test
    fun extractCandidatesFromLine_ignoresIpv4DatesTimesAndUnitDecimals() {
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("Gateway: 192.168.88.1 or 10.0.0.1", minLen = 4, maxLen = 16)
        )
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("Expires 2026-11-30 12/05/2026 10:30", minLen = 4, maxLen = 16)
        )
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("Balance 12.50 GB", minLen = 4, maxLen = 16)
        )
    }

    @Test
    fun extractCandidatesFromLine_handlesEasternDigitsWithSpaces() {
        val candidates = VoucherValidator.extractCandidatesFromLine(
            lineText = "الكرت ٤٥٦٧ ٨٩٠١",
            minLen = 6,
            maxLen = 12
        )
        assertEquals(listOf("45678901"), candidates)
    }

    @Test
    fun extractCandidatesFromLine_extractsVariableLengths10_12_14() {
        val pin10 = VoucherValidator.extractCandidatesFromLine(
            lineText = "كود الكرت: 1234 5678 90",
            minLen = 6,
            maxLen = 16
        )
        assertEquals(listOf("1234567890"), pin10)

        val pin12 = VoucherValidator.extractCandidatesFromLine(
            lineText = "PIN: 4012 - 5819 - 2314",
            minLen = 6,
            maxLen = 16
        )
        assertEquals(listOf("401258192314"), pin12)

        val pin14 = VoucherValidator.extractCandidatesFromLine(
            lineText = "الرمز 9812.3456.7890.12",
            minLen = 6,
            maxLen = 16
        )
        assertEquals(listOf("98123456789012"), pin14)
    }

    @Test
    fun evaluateCandidateScore_prioritizesVoucherContextOverNoise() {
        val pinScore = VoucherValidator.evaluateCandidateScore(
            candidate = "4567",
            lineText = "رمز الكرت 4567",
            blockText = "شبكة المجد - كود الدخول",
            lineHeight = 35,
            isCenteredX = true,
            isCenteredY = true
        )
        val phoneScore = VoucherValidator.evaluateCandidateScore(
            candidate = "771234567",
            lineText = "للتواصل هاتف: 771234567",
            blockText = "خدمة العملاء والمبيعات",
            lineHeight = 20,
            isCenteredX = false,
            isCenteredY = false
        )
        val yearScore = VoucherValidator.evaluateCandidateScore(
            candidate = "2026",
            lineText = "صلاحية الكرت 2026",
            blockText = "تاريخ الانتهاء",
            lineHeight = 20,
            isCenteredX = true,
            isCenteredY = false
        )

        assertTrue("Voucher PIN score must exceed phone number score", pinScore > phoneScore)
        assertTrue("Voucher PIN score must exceed calendar year score", pinScore > yearScore)
        assertTrue("Calendar year score should be penalized heavily", yearScore < 0)
    }

    @Test
    fun evaluateCandidateScore_prioritizesStandardVoucherLengthsAndPenalizesSerials() {
        val pin12Score = VoucherValidator.evaluateCandidateScore(
            candidate = "401258192314",
            lineText = "PIN: 401258192314",
            blockText = "كود كرت الدخول",
            lineHeight = 40,
            isCenteredX = true,
            isCenteredY = true
        )

        val serialScore = VoucherValidator.evaluateCandidateScore(
            candidate = "000012938475",
            lineText = "S/N: 000012938475",
            blockText = "الرقم التسلسلي للطباعة",
            lineHeight = 20,
            isCenteredX = false,
            isCenteredY = false
        )

        assertTrue("Standard voucher PIN score must exceed serial number score", pin12Score > serialScore)
        assertTrue("Serial with 0000 and negative context should have low/negative score", serialScore < 50)
    }

    @Test
    fun evaluateCandidateScore_lineNegativeOverridesBlockPositiveContext() {
        val pinLineScore = VoucherValidator.evaluateCandidateScore(
            candidate = "84729103",
            lineText = "كود الدخول: 84729103",
            blockText = "كرت شبكة النور\nكود الدخول: 84729103\nللدعم: 88123456",
            lineHeight = 30,
            isCenteredX = true,
            isCenteredY = true
        )
        val supportLineScore = VoucherValidator.evaluateCandidateScore(
            candidate = "88123456",
            lineText = "للدعم هاتف: 88123456",
            blockText = "كرت شبكة النور\nكود الدخول: 84729103\nللدعم هاتف: 88123456",
            lineHeight = 30,
            isCenteredX = true,
            isCenteredY = true
        )
        assertTrue("Actual PIN line must outscore support line in same block", pinLineScore > supportLineScore)
    }

    @Test
    fun isValidPin_acceptsTenDigitPinsStartingWithYemeniPrefixesWhileRejectingPhones() {
        assertTrue(VoucherValidator.isValidPin("7749201835", minLen = 7, maxLen = 14))
        assertTrue(VoucherValidator.isValidPin("7349201835", minLen = 7, maxLen = 14))
        assertTrue(VoucherValidator.isValidPin("7149201835", minLen = 7, maxLen = 14))
        assertTrue(VoucherValidator.isValidPin("7849201835", minLen = 7, maxLen = 14))
        assertTrue(VoucherValidator.isValidPin("7049201835", minLen = 7, maxLen = 14))
        assertTrue(VoucherValidator.isValidPin("0149201835", minLen = 7, maxLen = 14))

        assertFalse(VoucherValidator.isValidPin("771234567", minLen = 7, maxLen = 14))
        assertFalse(VoucherValidator.isValidPin("731234567", minLen = 7, maxLen = 14))
        assertFalse(VoucherValidator.isValidPin("711234567", minLen = 7, maxLen = 14))
        assertFalse(VoucherValidator.isValidPin("01234567", minLen = 7, maxLen = 14))
        assertFalse(VoucherValidator.isValidPin("96701234567", minLen = 7, maxLen = 14))
    }

    @Test
    fun extractCandidatesFromLine_stripsPipeAndBracketBorderArtifactsWithoutTurningIntoOne() {
        assertEquals(
            listOf("29079417"),
            VoucherValidator.extractCandidatesFromLine("|29079417", minLen = 4, maxLen = 14)
        )
        assertEquals(
            listOf("4012"),
            VoucherValidator.extractCandidatesFromLine("|4012|", minLen = 4, maxLen = 14)
        )
        assertEquals(
            listOf("2907941758"),
            VoucherValidator.extractCandidatesFromLine("[2907941758]", minLen = 4, maxLen = 14)
        )
    }

    @Test
    fun extractCandidatesFromLine_preventsDangerousSpaceMergingAcrossColumns() {
        assertEquals(
            listOf("8492019"),
            VoucherValidator.extractCandidatesFromLine("500 8492019", minLen = 4, maxLen = 14)
        )
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("800 7", minLen = 4, maxLen = 14)
        )
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("771234567 / 731234567", minLen = 4, maxLen = 14)
        )
    }

    @Test
    fun extractCandidatesFromLine_masksSpacedDatesAndWholeNumberUnits() {
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("21 10 2026", minLen = 4, maxLen = 14)
        )
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("2026 11 30", minLen = 4, maxLen = 14)
        )
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("800MB 500YR 200RY 24H 7D 1024KB", minLen = 4, maxLen = 14)
        )
    }

    @Test
    fun evaluateCandidateScore_rejectsCenteredLargeDenominations() {
        val score1000 = VoucherValidator.evaluateCandidateScore(
            candidate = "1000",
            lineText = "1000",
            blockText = "1000",
            lineHeight = 90,
            isCenteredX = true,
            isCenteredY = true
        )
        val score5000 = VoucherValidator.evaluateCandidateScore(
            candidate = "5000",
            lineText = "5000",
            blockText = "5000",
            lineHeight = 90,
            isCenteredX = true,
            isCenteredY = true
        )
        assertTrue("Centered large 1000 denomination must not score positive", score1000 < 0)
        assertTrue("Centered large 5000 denomination must not score positive", score5000 < 0)
        assertTrue(VoucherValidator.isLikelyDenomination("1000"))
        assertTrue(VoucherValidator.isLikelyDenomination("50"))
    }

    @Test
    fun extractCandidatesFromSegments_respectsGapsHeightMismatchAndSeparators() {
        // Wide horizontal gap prevents merging two 4-digit columns
        val wideGap = VoucherValidator.extractCandidatesFromSegments(
            lineText = "1234 5678",
            elements = listOf(
                ElementSegment("1234", left = 20, top = 100, right = 120, bottom = 140),
                ElementSegment("5678", left = 260, top = 100, right = 360, bottom = 140)
            ),
            lineHeight = 40,
            minLen = 7,
            maxLen = 14
        )
        assertEquals(emptyList<String>(), wideGap)

        // Height mismatch (< 0.65) prevents merging
        val heightMismatch = VoucherValidator.extractCandidatesFromSegments(
            lineText = "1234 5678",
            elements = listOf(
                ElementSegment("1234", left = 20, top = 100, right = 120, bottom = 140),
                ElementSegment("5678", left = 135, top = 110, right = 210, bottom = 132)
            ),
            lineHeight = 40,
            minLen = 7,
            maxLen = 14
        )
        assertEquals(emptyList<String>(), heightMismatch)

        // Balanced nearby chunks merge cleanly
        val tightBalanced = VoucherValidator.extractCandidatesFromSegments(
            lineText = "1234 5678 90",
            elements = listOf(
                ElementSegment("1234", left = 20, top = 100, right = 120, bottom = 140),
                ElementSegment("5678", left = 135, top = 100, right = 235, bottom = 140),
                ElementSegment("90", left = 250, top = 100, right = 300, bottom = 140)
            ),
            lineHeight = 40,
            minLen = 7,
            maxLen = 14
        )
        assertEquals(listOf("1234567890"), tightBalanced)
    }

    @Test
    fun isLikelySerialToken_detectsPrefixesAndShortLeadingZeros() {
        assertTrue(VoucherValidator.isLikelySerialToken("#1042", "1042"))
        assertTrue(VoucherValidator.isLikelySerialToken("No. 407573", "407573"))
        assertTrue(VoucherValidator.isLikelySerialToken("No: 407573", "407573"))
        assertTrue(VoucherValidator.isLikelySerialToken("S/N: 407573", "407573"))
        assertTrue(VoucherValidator.isLikelySerialToken("SN: 407573", "407573"))
        assertTrue(VoucherValidator.isLikelySerialToken("ID: 407573", "407573"))
        assertTrue(VoucherValidator.isLikelySerialToken("004075", "004075"))
        assertFalse(VoucherValidator.isLikelySerialToken("PIN: 8492017", "8492017"))
        assertFalse(VoucherValidator.isLikelySerialToken("|29079417|", "2907941"))
    }

    @Test
    fun isLikelySerialToken_handlesSeparatorsArabicAndBoundaries() {
        assertTrue(VoucherValidator.isLikelySerialToken("SN: 40 75-73", "407573"))
        assertTrue(VoucherValidator.isLikelySerialToken("Barcode: 40757312", "40757312"))
        assertTrue(VoucherValidator.isLikelySerialToken("باركود: 40757312", "40757312"))
        assertTrue(VoucherValidator.isLikelySerialToken("Serial No. [407573]", "407573"))
        assertTrue(VoucherValidator.isLikelySerialToken("رقم التسلسل: 407573", "407573"))
        assertTrue(VoucherValidator.isLikelySerialToken("سيريال: 407573", "407573"))
        assertTrue(VoucherValidator.isLikelySerialToken("Item # SN: 407573", "407573"))
        assertFalse(VoucherValidator.isLikelySerialToken("S/N: 29079417", "2907941"))
        assertFalse(VoucherValidator.isLikelySerialToken("SN: 407573 PIN: 2907941", "2907941"))
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("Barcode: 40757312 SN: 99887766", minLen = 4, maxLen = 16)
        )
        assertEquals(
            emptyList<String>(),
            VoucherValidator.extractCandidatesFromLine("SN: 12345O78 Barcode: 40757B12", minLen = 4, maxLen = 16)
        )
        assertTrue(VoucherValidator.isLikelySerialToken("SN: 12345O78", "12345078"))
        assertEquals(-999, VoucherValidator.evaluateCandidateScore("12345078", "SN: 12345O78", "SN: 12345O78", 60, true, true))
    }

    @Test
    fun voucherValidatorRegexes_avoidIcuPosixPropertyDelimiters() {
        val holders = listOf(
            VoucherValidator,
            OcrTextSanitizer,
            VoucherPatternFilter,
            VoucherCandidateExtractor
        )
        val regexFields = holders.flatMap { holder ->
            holder::class.java.declaredFields.mapNotNull { field ->
                field.isAccessible = true
                (field.get(holder) as? Regex)?.let { "${holder::class.java.simpleName}.${field.name}" to it.pattern }
            }
        }
        assertTrue(regexFields.isNotEmpty())
        for ((name, pattern) in regexFields) {
            assertFalse("$name contains ICU POSIX property opener '[:'", pattern.contains("[:"))
            assertFalse("$name contains ICU POSIX property closer ':]'", pattern.contains(":]"))
        }
    }
}

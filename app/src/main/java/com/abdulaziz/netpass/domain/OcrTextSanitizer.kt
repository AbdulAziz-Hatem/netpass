package com.abdulaziz.netpass.domain

internal object OcrTextSanitizer {

    private val LEADING_BORDER_REGEX = Regex("""(?<![A-Za-z0-9])[|\[\]]+(?=[A-Za-z0-9])""")
    private val TRAILING_BORDER_REGEX = Regex("""(?<=[A-Za-z0-9])[|\[\]]+(?![A-Za-z0-9])""")
    private val ALNUM_TOKEN_REGEX = Regex("""[A-Za-z0-9|]+""")
    private val OCR_CONFUSABLE_CHARS = setOf('O', 'o', 'I', 'l', '|', 'S', 's', 'B')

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

    fun stripBorderArtifacts(text: String): String {
        val noLeading = LEADING_BORDER_REGEX.replace(text, "")
        return TRAILING_BORDER_REGEX.replace(noLeading, "")
    }

    fun repairMixedDigitTokens(text: String): String {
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

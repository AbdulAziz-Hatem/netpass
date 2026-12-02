package com.abdulaziz.netpass.network

import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.domain.StringResolver
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.Locale

enum class MikrotikErrorType(val isTerminalForVoucher: Boolean) {
    INVALID_CREDENTIALS(isTerminalForVoucher = false),
    NOT_FOUND(isTerminalForVoucher = true),
    ALREADY_IN_USE(isTerminalForVoucher = true),
    UPTIME_LIMIT(isTerminalForVoucher = true),
    TRAFFIC_LIMIT(isTerminalForVoucher = true),
    NO_MORE_SESSIONS(isTerminalForVoucher = true),
    CREDIT_EXPIRED(isTerminalForVoucher = true),
    GENERIC_REJECTED(isTerminalForVoucher = false)
}

data class ChapChallenge(
    val chapId: ByteArray,
    val chapChallenge: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChapChallenge) return false
        return chapId.contentEquals(other.chapId) && chapChallenge.contentEquals(other.chapChallenge)
    }

    override fun hashCode(): Int {
        return 31 * chapId.contentHashCode() + chapChallenge.contentHashCode()
    }
}

object MikrotikErrorParser {

    private val CHARSET_META_REGEX = Regex("""(?i)<meta[^>]+charset=["']?([a-zA-Z0-9_-]+)""")
    private val HEX_MD5_CALL_REGEX = Regex("""hexMD5\(\s*(['"])([^'"]*)\1\s*\+[^+]+\+\s*(['"])([^'"]*)\3\s*\)""")
    private val CHAP_ID_INPUT_REGEX = Regex("""(?i)name=["']chap-id["'][^>]*value=["']([^"']*)["']""")
    private val CHAP_CHALLENGE_INPUT_REGEX = Regex("""(?i)name=["']chap-challenge["'][^>]*value=["']([^"']*)["']""")

    fun decodeResponseBody(bytes: ByteArray, contentTypeCharset: Charset?): String {
        if (contentTypeCharset != null) {
            return String(bytes, contentTypeCharset)
        }

        val preview = String(bytes, 0, minOf(bytes.size, 1024), Charsets.ISO_8859_1)
        val detectedCharsetName = CHARSET_META_REGEX.find(preview)?.groupValues?.get(1)

        val targetCharset = try {
            if (detectedCharsetName != null) Charset.forName(detectedCharsetName) else Charsets.UTF_8
        } catch (_: Exception) {
            try { Charset.forName("windows-1256") } catch (_: Exception) { Charsets.UTF_8 }
        }

        return String(bytes, targetCharset)
    }

    fun isLoginRedirect(statusCode: Int, locationHeader: String?): Boolean {
        return statusCode in 301..303 &&
            locationHeader?.contains("login", ignoreCase = true) == true
    }

    fun isStatusPageLoggedIn(html: String): Boolean {
        val hasLogout = html.contains("logout", ignoreCase = true) ||
            html.contains("action=\"\$(link-logout)\"")
        val isLoginPage = html.contains("""name="username"""", ignoreCase = true) ||
            html.contains("""name='username'""", ignoreCase = true) ||
            html.contains("""type="password"""", ignoreCase = true) ||
            html.contains("""type='password'""", ignoreCase = true)
        return hasLogout && !isLoginPage
    }

    fun extractErrorType(html: String): MikrotikErrorType? {
        val lower = html.lowercase(Locale.ROOT)
        return when {
            lower.contains("invalid username or password") ||
                lower.contains("invalid username") ||
                lower.contains("invalid password") ||
                lower.contains("invalid user") ||
                lower.contains("wrong password") ||
                lower.contains("wrong username") ||
                lower.contains("غير صحيحة") ||
                lower.contains("غير صحيح") -> MikrotikErrorType.INVALID_CREDENTIALS

            (lower.contains("user") && lower.contains("not found")) ||
                lower.contains("غير موجود") ||
                lower.contains("غير مسجل") -> MikrotikErrorType.NOT_FOUND

            lower.contains("already logged in") ||
                lower.contains("مستخدم حاليا") ||
                lower.contains("مستخدم حالياً") ||
                lower.contains("قيد الاستخدام") -> MikrotikErrorType.ALREADY_IN_USE

            lower.contains("uptime limit") ||
                lower.contains("انتهى وقت") -> MikrotikErrorType.UPTIME_LIMIT

            lower.contains("traffic limit") ||
                lower.contains("انتهى رصيد") ||
                lower.contains("نفذ رصيد") -> MikrotikErrorType.TRAFFIC_LIMIT

            lower.contains("no more sessions") ||
                lower.contains("استنفاذ الجلسات") -> MikrotikErrorType.NO_MORE_SESSIONS

            lower.contains("credit expired") ||
                lower.contains("منتهي الصلاحية") ||
                lower.contains("منتهي") -> MikrotikErrorType.CREDIT_EXPIRED

            lower.contains("""class="error"""") ||
                lower.contains("class='error'") ||
                lower.contains("""class="alert"""") ||
                lower.contains("class='alert'") -> MikrotikErrorType.GENERIC_REJECTED

            else -> null
        }
    }

    fun formatErrorMessage(errorType: MikrotikErrorType, strings: StringResolver): String {
        return when (errorType) {
            MikrotikErrorType.INVALID_CREDENTIALS -> strings.get(R.string.mikrotik_err_invalid_pin)
            MikrotikErrorType.NOT_FOUND -> strings.get(R.string.mikrotik_err_not_found)
            MikrotikErrorType.ALREADY_IN_USE -> strings.get(R.string.mikrotik_err_already_in_use)
            MikrotikErrorType.UPTIME_LIMIT -> strings.get(R.string.mikrotik_err_uptime_limit)
            MikrotikErrorType.TRAFFIC_LIMIT -> strings.get(R.string.mikrotik_err_traffic_limit)
            MikrotikErrorType.NO_MORE_SESSIONS -> strings.get(R.string.mikrotik_err_no_more_sessions)
            MikrotikErrorType.CREDIT_EXPIRED -> strings.get(R.string.mikrotik_err_credit_expired)
            MikrotikErrorType.GENERIC_REJECTED -> strings.get(R.string.mikrotik_err_generic_rejected)
        }
    }

    fun extractError(html: String): String? {
        return when (extractErrorType(html)) {
            MikrotikErrorType.INVALID_CREDENTIALS -> "رمز الكرت غير صحيح"
            MikrotikErrorType.NOT_FOUND -> "رمز الكرت غير موجود بالنظام"
            MikrotikErrorType.ALREADY_IN_USE -> "الكرت قيد الاستخدام في جهاز آخر حاليا"
            MikrotikErrorType.UPTIME_LIMIT -> "انتهى وقت الكرت المتاح"
            MikrotikErrorType.TRAFFIC_LIMIT -> "انتهى رصيد بيانات الكرت بالكامل"
            MikrotikErrorType.NO_MORE_SESSIONS -> "تم استنفاذ عدد الجلسات المسموح بها للكرت"
            MikrotikErrorType.CREDIT_EXPIRED -> "صلاحية الكرت منتهية"
            MikrotikErrorType.GENERIC_REJECTED -> "الراوتر رفض الكرت يرجى التأكد من الرمز"
            null -> null
        }
    }

    fun extractChapChallenge(html: String): ChapChallenge? {
        val hexMatch = HEX_MD5_CALL_REGEX.find(html)
        val rawId: String
        val rawChallenge: String
        if (hexMatch != null) {
            rawId = hexMatch.groupValues[2]
            rawChallenge = hexMatch.groupValues[4]
        } else {
            rawId = CHAP_ID_INPUT_REGEX.find(html)?.groupValues?.get(1).orEmpty()
            rawChallenge = CHAP_CHALLENGE_INPUT_REGEX.find(html)?.groupValues?.get(1).orEmpty()
        }

        if (rawId.isEmpty() || rawChallenge.isEmpty()) return null
        if (rawId.contains("$(") || rawChallenge.contains("$(")) return null

        val idBytes = decodeMikrotikEscapedBytes(rawId)
        val challengeBytes = decodeMikrotikEscapedBytes(rawChallenge)
        if (idBytes.isEmpty() || challengeBytes.isEmpty()) return null

        return ChapChallenge(chapId = idBytes, chapChallenge = challengeBytes)
    }

    fun computeChapResponse(password: String, chap: ChapChallenge): String {
        val md5 = MessageDigest.getInstance("MD5")
        md5.update(chap.chapId)
        md5.update(password.toByteArray(Charsets.UTF_8))
        md5.update(chap.chapChallenge)
        return md5.digest().joinToString("") { "%02x".format(it) }
    }

    fun decodeMikrotikEscapedBytes(raw: String): ByteArray {
        val out = ArrayList<Byte>(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                val next = raw[i + 1]
                when {
                    next in '0'..'7' -> {
                        var end = i + 2
                        while (end < raw.length && end < i + 4 && raw[end] in '0'..'7') {
                            end++
                        }
                        val octal = raw.substring(i + 1, end).toInt(8)
                        out.add((octal and 0xFF).toByte())
                        i = end
                    }

                    (next == 'x' || next == 'X') && i + 3 < raw.length -> {
                        val hexVal = raw.substring(i + 2, i + 4).toIntOrNull(16)
                        if (hexVal != null) {
                            out.add((hexVal and 0xFF).toByte())
                            i += 4
                        } else {
                            out.add(ch.code.toByte())
                            i++
                        }
                    }

                    else -> {
                        out.add(next.code.toByte())
                        i += 2
                    }
                }
            } else {
                out.add(ch.code.toByte())
                i++
            }
        }
        return out.toByteArray()
    }
}

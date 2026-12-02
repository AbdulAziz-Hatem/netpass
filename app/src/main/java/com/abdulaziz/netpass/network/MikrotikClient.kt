package com.abdulaziz.netpass.network

import android.content.Context
import android.util.Log
import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.di.AndroidStringResolver
import com.abdulaziz.netpass.domain.GatewayHostValidator
import com.abdulaziz.netpass.domain.StringResolver
import com.abdulaziz.netpass.domain.VoucherValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.util.Locale

internal data class GatewayHttpResponse(
    val code: Int,
    val isSuccessful: Boolean,
    val locationHeader: String?,
    val body: String
)

internal interface GatewayHttpTransport {
    suspend fun get(url: String, followRedirects: Boolean): GatewayHttpResponse
    suspend fun postForm(url: String, fields: Map<String, String>): GatewayHttpResponse
    suspend fun probeGenerate204(): Boolean
}

internal interface NetworkEnvironment {
    fun isWifiConnected(): Boolean
    fun isVpnActive(): Boolean
    fun getActiveGatewayIp(): String
    fun createScopedTransport(): GatewayHttpTransport?
}

class MikrotikGatewayClient private constructor(
    private val strings: StringResolver,
    private val networkEnvironment: NetworkEnvironment
) : HotspotAuthClient {

    constructor(
        context: Context,
        baseClient: OkHttpClient = defaultClient,
        baseNoRedirectClient: OkHttpClient = defaultNoRedirectClient
    ) : this(
        strings = AndroidStringResolver(context),
        networkEnvironment = AndroidNetworkEnvironment(context, baseClient, baseNoRedirectClient)
    )

    internal constructor(
        strings: StringResolver,
        environment: NetworkEnvironment,
        @Suppress("UNUSED_PARAMETER") testMarker: Unit = Unit
    ) : this(strings, environment)

    override fun isWifiConnected(): Boolean = networkEnvironment.isWifiConnected()

    override fun isVpnActive(): Boolean = networkEnvironment.isVpnActive()

    override fun getActiveGatewayIp(): String = networkEnvironment.getActiveGatewayIp()

    override suspend fun login(pin: String, customGateway: String): LoginResult =
        withContext(Dispatchers.IO) {
            val cleanPin = VoucherValidator.normalizeToAsciiDigits(pin)
            if (cleanPin.length < VoucherValidator.MIN_ALLOWED_LENGTH) {
                val msg = strings.get(R.string.msg_pin_incomplete, VoucherValidator.MIN_ALLOWED_LENGTH)
                return@withContext LoginResult(success = false, message = msg)
            }

            val transport = networkEnvironment.createScopedTransport()
                ?: return@withContext LoginResult(
                    success = false,
                    message = strings.get(R.string.msg_wifi_required)
                )

            if (networkEnvironment.isVpnActive()) {
                return@withContext LoginResult(
                    success = false,
                    message = strings.get(R.string.msg_vpn_active)
                )
            }

            val detectedGateway = networkEnvironment.getActiveGatewayIp()
            val targetHost = GatewayHostValidator.resolveTargetHost(
                customGateway = customGateway,
                detectedGateway = detectedGateway
            ) ?: return@withContext LoginResult(
                success = false,
                message = strings.get(R.string.msg_invalid_custom_gateway)
            )

            val preCheck = inspectPortalBeforeLogin(transport, targetHost)
            if (preCheck.alreadyLoggedIn) {
                val msg = strings.get(R.string.msg_already_connected)
                return@withContext LoginResult(success = true, message = msg, spokenMessage = msg)
            }

            val payloads = listOf(
                Pair(cleanPin, ""),
                Pair(cleanPin, cleanPin)
            )

            var activeChapChallenge = preCheck.chapChallenge
            var lastPostBody = ""
            var lastDetectedError = ""
            var lastConnectionError = ""

            for ((index, credentials) in payloads.withIndex()) {
                currentCoroutineContext().ensureActive()
                val (user, pass) = credentials
                try {
                    if (index > 0 && activeChapChallenge != null) {
                        val inlineChap = MikrotikErrorParser.extractChapChallenge(lastPostBody)
                        if (inlineChap != null) {
                            activeChapChallenge = inlineChap
                        } else {
                            val refreshed = inspectPortalBeforeLogin(transport, targetHost)
                            if (refreshed.alreadyLoggedIn) {
                                val msg = strings.get(R.string.msg_already_connected)
                                return@withContext LoginResult(success = true, message = msg, spokenMessage = msg)
                            }
                            if (refreshed.chapChallenge != null) {
                                activeChapChallenge = refreshed.chapChallenge
                            }
                        }
                    }

                    val fields = linkedMapOf("username" to user)
                    val currentChap = activeChapChallenge
                    if (pass.isNotEmpty()) {
                        val effectivePass = if (currentChap != null) {
                            MikrotikErrorParser.computeChapResponse(pass, currentChap)
                        } else {
                            pass
                        }
                        fields["password"] = effectivePass
                    } else if (currentChap != null) {
                        fields["password"] = MikrotikErrorParser.computeChapResponse("", currentChap)
                    }
                    fields["dst"] = "http://$targetHost/status"

                    val postResponse = transport.postForm("http://$targetHost/login", fields)
                    lastPostBody = postResponse.body
                    val errorType = MikrotikErrorParser.extractErrorType(postResponse.body)
                    if (errorType != null) {
                        val mappedError = MikrotikErrorParser.formatErrorMessage(errorType, strings)
                        if (errorType.isTerminalForVoucher) {
                            return@withContext LoginResult(false, mappedError)
                        }
                        lastDetectedError = mappedError
                        continue
                    }

                    if (isPostLoginRedirectFailure(postResponse)) {
                        lastDetectedError = strings.get(R.string.mikrotik_err_redirect_login)
                        continue
                    }

                    delay(300)
                    currentCoroutineContext().ensureActive()
                    val verifyResult = checkActualLoginStatus(transport, targetHost)
                    if (verifyResult.loggedIn) {
                        val isArabic = Locale.getDefault().language == "ar"
                        val spokenPin = VoucherValidator.formatPinForSpeech(cleanPin, isArabic)
                        return@withContext LoginResult(
                            success = true,
                            message = strings.get(R.string.msg_login_success_visual, cleanPin),
                            spokenMessage = strings.get(R.string.msg_login_success_spoken, spokenPin)
                        )
                    } else if (verifyResult.errorMessage.isNotEmpty()) {
                        if (verifyResult.isTerminal) {
                            return@withContext LoginResult(false, verifyResult.errorMessage)
                        }
                        lastDetectedError = verifyResult.errorMessage
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastPostBody = ""
                    Log.w(TAG, "Login attempt failed for host=$targetHost", e)
                    if (lastConnectionError.isEmpty()) {
                        lastConnectionError = strings.get(
                            R.string.msg_login_connection_error,
                            e.message ?: "IO"
                        )
                    }
                }
            }

            val finalError = when {
                lastDetectedError.isNotEmpty() -> lastDetectedError
                lastConnectionError.isNotEmpty() -> lastConnectionError
                else -> strings.get(R.string.msg_login_failed_generic)
            }

            LoginResult(false, finalError)
        }

    private data class PortalPreCheck(
        val alreadyLoggedIn: Boolean = false,
        val chapChallenge: ChapChallenge? = null
    )

    private data class StatusCheckResult(
        val loggedIn: Boolean,
        val errorMessage: String = "",
        val isTerminal: Boolean = false
    )

    private suspend fun inspectPortalBeforeLogin(
        transport: GatewayHttpTransport,
        host: String
    ): PortalPreCheck {
        return try {
            val loginRes = transport.get("http://$host/login", followRedirects = false)
            if (loginRes.code in 301..303 &&
                loginRes.locationHeader?.contains("status", ignoreCase = true) == true
            ) {
                val statusCheck = checkActualLoginStatus(transport, host)
                if (statusCheck.loggedIn) {
                    return PortalPreCheck(alreadyLoggedIn = true)
                }
            }
            if (loginRes.isSuccessful && MikrotikErrorParser.isStatusPageLoggedIn(loginRes.body)) {
                return PortalPreCheck(alreadyLoggedIn = true)
            }
            val chap = MikrotikErrorParser.extractChapChallenge(loginRes.body)
            PortalPreCheck(alreadyLoggedIn = false, chapChallenge = chap)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Pre-login portal probe skipped for host=$host", e)
            PortalPreCheck()
        }
    }

    private suspend fun checkActualLoginStatus(
        transport: GatewayHttpTransport,
        host: String
    ): StatusCheckResult {
        return try {
            val res = transport.get("http://$host/status", followRedirects = false)
            if (MikrotikErrorParser.isLoginRedirect(res.code, res.locationHeader)) {
                return StatusCheckResult(
                    loggedIn = false,
                    errorMessage = strings.get(R.string.mikrotik_err_redirect_login)
                )
            }

            if (res.isSuccessful && MikrotikErrorParser.isStatusPageLoggedIn(res.body)) {
                return StatusCheckResult(loggedIn = true)
            }

            if (res.isSuccessful) {
                val bodyErr = MikrotikErrorParser.extractErrorType(res.body)
                if (bodyErr != null) {
                    return StatusCheckResult(
                        loggedIn = false,
                        errorMessage = MikrotikErrorParser.formatErrorMessage(bodyErr, strings),
                        isTerminal = bodyErr.isTerminalForVoucher
                    )
                }
            }

            StatusCheckResult(loggedIn = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Status check failed for host=$host; falling back to 204 probe", e)
            if (transport.probeGenerate204()) {
                StatusCheckResult(loggedIn = true)
            } else {
                StatusCheckResult(
                    loggedIn = false,
                    errorMessage = strings.get(R.string.mikrotik_err_no_internet)
                )
            }
        }
    }

    private fun isPostLoginRedirectFailure(response: GatewayHttpResponse): Boolean {
        if (response.code !in 301..303) return false
        val location = response.locationHeader ?: return false
        // /alogin is MikroTik's post-login success page and contains the substring "login".
        if (isAloginRedirectTarget(location)) return false
        return MikrotikErrorParser.isLoginRedirect(response.code, location)
    }

    private fun isAloginRedirectTarget(location: String): Boolean {
        val path = location
            .substringBefore('?')
            .substringBefore('#')
            .trim()
            .trimEnd('/')
            .lowercase(Locale.ROOT)
        return path == "alogin" ||
            path == "alogin.html" ||
            path.endsWith("/alogin") ||
            path.endsWith("/alogin.html")
    }

    companion object {
        private const val TAG = "MikrotikClient"
        internal const val MAX_RESPONSE_BYTES = WifiHttpTransportSupport.MAX_RESPONSE_BYTES
        internal const val MAX_REDIRECTS = WifiHttpTransportSupport.MAX_REDIRECTS

        internal fun resolveSafeSameHostRedirect(
            requestUrl: String,
            locationHeader: String?
        ): String? = WifiHttpTransportSupport.resolveSafeSameHostRedirect(requestUrl, locationHeader)

        internal fun resolveSafeSameHostRedirect(
            requestUrl: HttpUrl,
            locationHeader: String?
        ): HttpUrl? = WifiHttpTransportSupport.resolveSafeSameHostRedirect(requestUrl, locationHeader)

        internal fun buildSafeRedirectRequest(
            currentRequest: Request,
            statusCode: Int,
            locationHeader: String?
        ): Request? = WifiHttpTransportSupport.buildSafeRedirectRequest(currentRequest, statusCode, locationHeader)

        internal fun readBoundedBodyBytes(body: ResponseBody?): ByteArray =
            WifiHttpTransportSupport.readBoundedBodyBytes(body)

        val defaultClient: OkHttpClient
            get() = WifiHttpTransportSupport.defaultClient

        val defaultNoRedirectClient: OkHttpClient
            get() = WifiHttpTransportSupport.defaultNoRedirectClient
    }
}

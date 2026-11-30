package com.abdulaziz.netpass.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Log
import com.abdulaziz.netpass.R
import com.abdulaziz.netpass.domain.AndroidStringResolver
import com.abdulaziz.netpass.domain.GatewayHostValidator
import com.abdulaziz.netpass.domain.StringResolver
import com.abdulaziz.netpass.domain.VoucherValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

internal data class GatewayHttpResponse(
    val code: Int,
    val isSuccessful: Boolean,
    val locationHeader: String?,
    val body: String
)

internal interface GatewayHttpTransport {
    fun get(url: String, followRedirects: Boolean): GatewayHttpResponse
    fun postForm(url: String, fields: Map<String, String>): GatewayHttpResponse
    fun probeGenerate204(): Boolean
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

            var lastDetectedError = ""
            var lastConnectionError = ""

            for ((user, pass) in payloads) {
                try {
                    val fields = linkedMapOf("username" to user)
                    if (pass.isNotEmpty()) {
                        val effectivePass = if (preCheck.chapChallenge != null) {
                            MikrotikErrorParser.computeChapResponse(pass, preCheck.chapChallenge)
                        } else {
                            pass
                        }
                        fields["password"] = effectivePass
                    } else if (preCheck.chapChallenge != null) {
                        fields["password"] = MikrotikErrorParser.computeChapResponse("", preCheck.chapChallenge)
                    }
                    fields["dst"] = "http://$targetHost/status"

                    val postResponse = transport.postForm("http://$targetHost/login", fields)
                    val errorType = MikrotikErrorParser.extractErrorType(postResponse.body)
                    if (errorType != null) {
                        val mappedError = MikrotikErrorParser.formatErrorMessage(errorType, strings)
                        if (errorType.isTerminalForVoucher) {
                            return@withContext LoginResult(false, mappedError)
                        }
                        lastDetectedError = mappedError
                        continue
                    }

                    delay(300)
                    val verifyResult = checkActualLoginStatus(transport, targetHost)
                    if (verifyResult.success) {
                        val isArabic = Locale.getDefault().language == "ar"
                        val spokenPin = VoucherValidator.formatPinForSpeech(cleanPin, isArabic)
                        return@withContext LoginResult(
                            success = true,
                            message = strings.get(R.string.msg_login_success_visual, cleanPin),
                            spokenMessage = strings.get(R.string.msg_login_success_spoken, spokenPin)
                        )
                    } else if (verifyResult.message.isNotEmpty()) {
                        lastDetectedError = strings.get(R.string.msg_login_rejected)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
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

    private fun inspectPortalBeforeLogin(
        transport: GatewayHttpTransport,
        host: String
    ): PortalPreCheck {
        return try {
            val loginRes = transport.get("http://$host/login", followRedirects = false)
            if (loginRes.code in 301..303 &&
                loginRes.locationHeader?.contains("status", ignoreCase = true) == true
            ) {
                val statusCheck = checkActualLoginStatus(transport, host)
                if (statusCheck.success) {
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

    private fun checkActualLoginStatus(
        transport: GatewayHttpTransport,
        host: String
    ): LoginResult {
        return try {
            val res = transport.get("http://$host/status", followRedirects = false)
            if (MikrotikErrorParser.isLoginRedirect(res.code, res.locationHeader)) {
                return LoginResult(false, strings.get(R.string.mikrotik_err_redirect_login))
            }

            if (res.isSuccessful && MikrotikErrorParser.isStatusPageLoggedIn(res.body)) {
                return LoginResult(true, "")
            }

            if (res.isSuccessful) {
                val bodyErr = MikrotikErrorParser.extractErrorType(res.body)
                if (bodyErr != null) {
                    return LoginResult(false, MikrotikErrorParser.formatErrorMessage(bodyErr, strings))
                }
            }

            LoginResult(false, "")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Status check failed for host=$host; falling back to 204 probe", e)
            if (transport.probeGenerate204()) {
                LoginResult(true, "")
            } else {
                LoginResult(false, strings.get(R.string.mikrotik_err_no_internet))
            }
        }
    }

    private class AndroidNetworkEnvironment(
        context: Context,
        private val baseClient: OkHttpClient,
        private val baseNoRedirectClient: OkHttpClient
    ) : NetworkEnvironment {

        private val appContext = context.applicationContext

        override fun isWifiConnected(): Boolean {
            val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
            return findWifiNetwork(cm) != null
        }

        override fun isVpnActive(): Boolean {
            val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }

        override fun getActiveGatewayIp(): String {
            try {
                val cm = appContext.getSystemService(ConnectivityManager::class.java)
                val wifiNetwork = findWifiNetwork(cm) ?: cm?.activeNetwork
                if (wifiNetwork != null) {
                    val linkProps = cm?.getLinkProperties(wifiNetwork)
                    val defaultRoute = linkProps?.routes?.firstOrNull { it.isDefaultRoute && it.hasGateway() }
                        ?: linkProps?.routes?.firstOrNull { it.hasGateway() }
                    val gatewayAddress = defaultRoute?.gateway?.hostAddress
                    if (!gatewayAddress.isNullOrEmpty()) {
                        return gatewayAddress
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading active gateway via LinkProperties", e)
            }

            try {
                @Suppress("DEPRECATION")
                val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val dhcp = wifiManager?.dhcpInfo
                if (dhcp != null && dhcp.gateway != 0) {
                    val ip = dhcp.gateway
                    return String.format(
                        Locale.US,
                        "%d.%d.%d.%d",
                        ip and 0xff,
                        ip shr 8 and 0xff,
                        ip shr 16 and 0xff,
                        ip shr 24 and 0xff
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed reading gateway via legacy DhcpInfo", e)
            }

            return ""
        }

        override fun createScopedTransport(): GatewayHttpTransport? {
            val cm = appContext.getSystemService(ConnectivityManager::class.java)
            val wifiNetwork = findWifiNetwork(cm) ?: return null

            val wifiDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    return try {
                        wifiNetwork.getAllByName(hostname).toList()
                    } catch (e: Exception) {
                        try {
                            InetAddress.getAllByName(hostname).toList()
                        } catch (_: Exception) {
                            throw UnknownHostException("Unable to resolve host: $hostname").apply {
                                initCause(e)
                            }
                        }
                    }
                }
            }

            val scopedClient = baseClient.newBuilder()
                .socketFactory(wifiNetwork.socketFactory)
                .dns(wifiDns)
                .build()
            val scopedNoRedirectClient = baseNoRedirectClient.newBuilder()
                .socketFactory(wifiNetwork.socketFactory)
                .dns(wifiDns)
                .build()

            return OkHttpGatewayTransport(scopedClient, scopedNoRedirectClient)
        }

        private fun findWifiNetwork(cm: ConnectivityManager?): Network? {
            val active = cm?.activeNetwork
            if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                return active
            }
            @Suppress("DEPRECATION")
            return cm?.allNetworks?.firstOrNull { network ->
                cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }
    }

    private class OkHttpGatewayTransport(
        private val client: OkHttpClient,
        private val noRedirectClient: OkHttpClient
    ) : GatewayHttpTransport {

        override fun get(url: String, followRedirects: Boolean): GatewayHttpResponse {
            val req = Request.Builder().url(url).get().build()
            val targetClient = if (followRedirects) client else noRedirectClient
            return targetClient.newCall(req).execute().use { res ->
                val bytes = res.body?.bytes() ?: ByteArray(0)
                val body = MikrotikErrorParser.decodeResponseBody(bytes, res.body?.contentType()?.charset())
                GatewayHttpResponse(
                    code = res.code,
                    isSuccessful = res.isSuccessful,
                    locationHeader = res.header("Location"),
                    body = body
                )
            }
        }

        override fun postForm(url: String, fields: Map<String, String>): GatewayHttpResponse {
            val formBuilder = FormBody.Builder()
            for ((k, v) in fields) {
                formBuilder.add(k, v)
            }
            val req = Request.Builder().url(url).post(formBuilder.build()).build()
            return client.newCall(req).execute().use { res ->
                val bytes = res.body?.bytes() ?: ByteArray(0)
                val body = MikrotikErrorParser.decodeResponseBody(bytes, res.body?.contentType()?.charset())
                GatewayHttpResponse(
                    code = res.code,
                    isSuccessful = res.isSuccessful,
                    locationHeader = res.header("Location"),
                    body = body
                )
            }
        }

        override fun probeGenerate204(): Boolean {
            return try {
                val req = Request.Builder()
                    .url("http://connectivitycheck.gstatic.com/generate_204")
                    .get()
                    .build()
                noRedirectClient.newCall(req).execute().use { it.code == 204 }
            } catch (e: Exception) {
                Log.w(TAG, "Connectivity 204 probe failed", e)
                false
            }
        }
    }

    companion object {
        private const val TAG = "MikrotikClient"

        val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(2500, TimeUnit.MILLISECONDS)
                .readTimeout(2500, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .build()
        }

        val defaultNoRedirectClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(2000, TimeUnit.MILLISECONDS)
                .readTimeout(2000, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }
    }
}

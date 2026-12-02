package com.abdulaziz.netpass.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object WifiHttpTransportSupport {
    internal const val MAX_RESPONSE_BYTES = 262_144
    internal const val MAX_REDIRECTS = 3
    private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

    internal fun resolveSafeSameHostRedirect(
        requestUrl: String,
        locationHeader: String?
    ): String? {
        val base = requestUrl.toHttpUrlOrNull() ?: return null
        return resolveSafeSameHostRedirect(base, locationHeader)?.toString()
    }

    internal fun resolveSafeSameHostRedirect(
        requestUrl: HttpUrl,
        locationHeader: String?
    ): HttpUrl? {
        val location = locationHeader?.trim()
        if (location.isNullOrEmpty()) return null
        val resolved = requestUrl.resolve(location) ?: return null
        if (resolved.scheme != "http" && resolved.scheme != "https") return null
        if (!resolved.host.equals(requestUrl.host, ignoreCase = true)) return null
        if (resolved.port != requestUrl.port) return null
        if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) return null
        return resolved
    }

    internal fun buildSafeRedirectRequest(
        currentRequest: Request,
        statusCode: Int,
        locationHeader: String?
    ): Request? {
        if (statusCode !in REDIRECT_STATUS_CODES) return null
        val targetUrl = resolveSafeSameHostRedirect(currentRequest.url, locationHeader) ?: return null
        return when (statusCode) {
            301, 302, 303 -> {
                currentRequest.newBuilder()
                    .url(targetUrl)
                    .get()
                    .removeHeader("Content-Length")
                    .removeHeader("Content-Type")
                    .removeHeader("Transfer-Encoding")
                    .build()
            }
            307, 308 -> {
                currentRequest.newBuilder()
                    .url(targetUrl)
                    .build()
            }
            else -> null
        }
    }

    internal fun readBoundedBodyBytes(body: ResponseBody?): ByteArray {
        if (body == null) return ByteArray(0)
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var totalRead = 0
        body.source().inputStream().use { input ->
            while (totalRead < MAX_RESPONSE_BYTES) {
                val toRead = minOf(buffer.size, MAX_RESPONSE_BYTES - totalRead)
                val bytesRead = input.read(buffer, 0, toRead)
                if (bytesRead == -1) break
                out.write(buffer, 0, bytesRead)
                totalRead += bytesRead
            }
        }
        return out.toByteArray()
    }

    val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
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

internal class AndroidNetworkEnvironment(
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
            val wifiNetwork = findWifiNetwork(cm) ?: return ""
            val linkProps = cm?.getLinkProperties(wifiNetwork)
            val routes = linkProps?.routes
            val defaultRoute =
                routes?.firstOrNull { it.isDefaultRoute && it.hasUsableGateway() && it.gateway is Inet4Address }
                    ?: routes?.firstOrNull { it.hasUsableGateway() && it.gateway is Inet4Address }
                    ?: routes?.firstOrNull { it.isDefaultRoute && it.hasUsableGateway() }
                    ?: routes?.firstOrNull { it.hasUsableGateway() }
            val gatewayAddress = defaultRoute?.gateway?.hostAddress
            if (!gatewayAddress.isNullOrEmpty()) {
                return gatewayAddress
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
                val addresses = try {
                    wifiNetwork.getAllByName(hostname).toList()
                } catch (e: Exception) {
                    throw UnknownHostException("Unable to resolve host: $hostname").apply {
                        initCause(e)
                    }
                }
                val filtered = addresses.filter {
                    !it.isAnyLocalAddress &&
                        !it.isLoopbackAddress &&
                        !it.isLinkLocalAddress &&
                        !it.isMulticastAddress
                }
                if (filtered.isEmpty()) {
                    throw UnknownHostException("Unable to resolve safe gateway host: $hostname")
                }
                return filtered
            }
        }

        val scopedClient = baseClient.newBuilder()
            .socketFactory(wifiNetwork.socketFactory)
            .dns(wifiDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val scopedNoRedirectClient = baseNoRedirectClient.newBuilder()
            .socketFactory(wifiNetwork.socketFactory)
            .dns(wifiDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        return OkHttpGatewayTransport(scopedClient, scopedNoRedirectClient)
    }

    private fun RouteInfo.hasUsableGateway(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            hasGateway()
        } else {
            val gw = gateway
            gw != null && !gw.isAnyLocalAddress
        }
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

    private companion object {
        private const val TAG = "AndroidNetworkEnv"
    }
}

internal class OkHttpGatewayTransport(
    private val client: OkHttpClient,
    private val noRedirectClient: OkHttpClient
) : GatewayHttpTransport {

    override suspend fun get(url: String, followRedirects: Boolean): GatewayHttpResponse {
        val req = Request.Builder().url(url).get().build()
        val targetClient = if (followRedirects) client else noRedirectClient
        return executeWithSafeRedirects(targetClient, req, followRedirects)
    }

    override suspend fun postForm(url: String, fields: Map<String, String>): GatewayHttpResponse {
        val formBuilder = FormBody.Builder()
        for ((k, v) in fields) {
            formBuilder.add(k, v)
        }
        val req = Request.Builder().url(url).post(formBuilder.build()).build()
        return executeWithSafeRedirects(client, req, followRedirects = true)
    }

    private suspend fun executeWithSafeRedirects(
        httpClient: OkHttpClient,
        initialRequest: Request,
        followRedirects: Boolean
    ): GatewayHttpResponse {
        var currentRequest = initialRequest
        var redirectsFollowed = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            var nextRedirect: Request? = null
            val response = httpClient.newCall(currentRequest).executeCancellably { res ->
                val location = res.header("Location")
                val candidate = if (followRedirects && redirectsFollowed < WifiHttpTransportSupport.MAX_REDIRECTS) {
                    WifiHttpTransportSupport.buildSafeRedirectRequest(currentRequest, res.code, location)
                } else {
                    null
                }
                if (candidate != null) {
                    nextRedirect = candidate
                    null
                } else {
                    val charset = res.body?.contentType()?.charset()
                    val bytes = WifiHttpTransportSupport.readBoundedBodyBytes(res.body)
                    val body = MikrotikErrorParser.decodeResponseBody(bytes, charset)
                    GatewayHttpResponse(
                        code = res.code,
                        isSuccessful = res.isSuccessful,
                        locationHeader = location,
                        body = body
                    )
                }
            }
            val redirect = nextRedirect
            if (redirect != null) {
                redirectsFollowed++
                currentRequest = redirect
                continue
            }
            if (response != null) {
                return response
            }
        }
    }

    override suspend fun probeGenerate204(): Boolean {
        return try {
            val req = Request.Builder()
                .url("http://connectivitycheck.gstatic.com/generate_204")
                .get()
                .build()
            noRedirectClient.newCall(req).executeCancellably { it.code == 204 }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Connectivity 204 probe failed", e)
            false
        }
    }

    private suspend fun <T> Call.executeCancellably(
        parseResponse: (Response) -> T
    ): T = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { res ->
                        if (!cont.isActive) return
                        val parsed = parseResponse(res)
                        if (cont.isActive) {
                            cont.resume(parsed)
                        }
                    }
                } catch (t: Throwable) {
                    if (cont.isActive) {
                        cont.resumeWithException(t)
                    }
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }
        })
    }

    private companion object {
        private const val TAG = "OkHttpGatewayTransport"
    }
}

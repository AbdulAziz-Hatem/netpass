package com.abdulaziz.netpass

import com.abdulaziz.netpass.domain.StringResolver
import com.abdulaziz.netpass.network.GatewayHttpResponse
import com.abdulaziz.netpass.network.GatewayHttpTransport
import com.abdulaziz.netpass.network.MikrotikGatewayClient
import com.abdulaziz.netpass.network.NetworkEnvironment
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MikrotikClientTest {

    private val resolver = object : StringResolver {
        override fun get(resId: Int, vararg formatArgs: Any): String {
            return when (resId) {
                R.string.msg_pin_incomplete -> "PIN_TOO_SHORT"
                R.string.msg_wifi_required -> "WIFI_REQUIRED"
                R.string.msg_vpn_active -> "VPN_ACTIVE"
                R.string.msg_invalid_custom_gateway -> "INVALID_GATEWAY"
                R.string.msg_already_connected -> "ALREADY_CONNECTED"
                R.string.msg_login_success_visual -> "SUCCESS:${formatArgs.firstOrNull()}"
                R.string.msg_login_success_spoken -> "SPOKEN:${formatArgs.firstOrNull()}"
                R.string.msg_login_rejected -> "REJECTED"
                R.string.msg_login_failed_generic -> "FAILED_GENERIC"
                R.string.mikrotik_err_invalid_pin -> "ERR_INVALID_PIN"
                R.string.mikrotik_err_uptime_limit -> "ERR_UPTIME_LIMIT"
                R.string.mikrotik_err_redirect_login -> "ERR_REDIRECT_LOGIN"
                else -> "RES_$resId"
            }
        }
    }

    @Test
    fun login_fallsBackToPinAsPasswordWhenEmptyPasswordRejectedWithInvalidCredentials() = runTest {
        val postedPayloads = mutableListOf<Map<String, String>>()
        val transport = object : GatewayHttpTransport {
            override fun get(url: String, followRedirects: Boolean): GatewayHttpResponse {
                return when {
                    url.endsWith("/login") -> GatewayHttpResponse(200, true, null, "<form><input name='username'/></form>")
                    url.endsWith("/status") -> GatewayHttpResponse(200, true, null, "<form action='/logout'>Logout</form>")
                    else -> GatewayHttpResponse(404, false, null, "")
                }
            }

            override fun postForm(url: String, fields: Map<String, String>): GatewayHttpResponse {
                postedPayloads.add(fields)
                return if (!fields.containsKey("password")) {
                    GatewayHttpResponse(200, true, null, "<div class='error'>Invalid username or password</div>")
                } else {
                    GatewayHttpResponse(200, true, null, "<html><body>OK</body></html>")
                }
            }

            override fun probeGenerate204(): Boolean = false
        }

        val client = MikrotikGatewayClient(resolver, FakeNetworkEnvironment(transport = transport))
        val result = client.login("12345678", customGateway = "")

        assertTrue(result.success)
        assertEquals(2, postedPayloads.size)
        assertEquals("12345678", postedPayloads[0]["username"])
        assertFalse(postedPayloads[0].containsKey("password"))
        assertEquals("12345678", postedPayloads[1]["username"])
        assertEquals("12345678", postedPayloads[1]["password"])
        assertTrue(result.message.contains("12345678"))
        assertTrue(result.spokenMessage.contains("1"))
    }

    @Test
    fun login_stopsImmediatelyOnTerminalVoucherErrorWithoutTryingSecondPayload() = runTest {
        val postedPayloads = mutableListOf<Map<String, String>>()
        val transport = object : GatewayHttpTransport {
            override fun get(url: String, followRedirects: Boolean): GatewayHttpResponse {
                return GatewayHttpResponse(200, true, null, "<form><input name='username'/></form>")
            }

            override fun postForm(url: String, fields: Map<String, String>): GatewayHttpResponse {
                postedPayloads.add(fields)
                return GatewayHttpResponse(200, true, null, "<div>Uptime limit reached</div>")
            }

            override fun probeGenerate204(): Boolean = false
        }

        val client = MikrotikGatewayClient(resolver, FakeNetworkEnvironment(transport = transport))
        val result = client.login("12345678", customGateway = "")

        assertFalse(result.success)
        assertEquals("ERR_UPTIME_LIMIT", result.message)
        assertEquals(1, postedPayloads.size)
    }

    @Test
    fun login_returnsAlreadyConnectedWhenPreCheckStatusIsLoggedIn() = runTest {
        var postCount = 0
        val transport = object : GatewayHttpTransport {
            override fun get(url: String, followRedirects: Boolean): GatewayHttpResponse {
                return GatewayHttpResponse(200, true, null, "<form action='/logout'><button>Logout</button></form>")
            }

            override fun postForm(url: String, fields: Map<String, String>): GatewayHttpResponse {
                postCount++
                return GatewayHttpResponse(200, true, null, "")
            }

            override fun probeGenerate204(): Boolean = true
        }

        val client = MikrotikGatewayClient(resolver, FakeNetworkEnvironment(transport = transport))
        val result = client.login("12345678", customGateway = "")

        assertTrue(result.success)
        assertEquals("ALREADY_CONNECTED", result.message)
        assertEquals(0, postCount)
    }

    @Test
    fun login_usesDetectedGatewayAndChapMd5WhenChapChallengeIsPresent() = runTest {
        val requestedUrls = mutableListOf<String>()
        val postedPayloads = mutableListOf<Map<String, String>>()
        val transport = object : GatewayHttpTransport {
            override fun get(url: String, followRedirects: Boolean): GatewayHttpResponse {
                requestedUrls.add(url)
                return when {
                    url.endsWith("/login") -> GatewayHttpResponse(
                        200,
                        true,
                        null,
                        """<script>hexMD5('\001\002' + document.login.password.value + '\003\004');</script>"""
                    )
                    url.endsWith("/status") -> GatewayHttpResponse(200, true, null, "<form action='/logout'>Logout</form>")
                    else -> GatewayHttpResponse(404, false, null, "")
                }
            }

            override fun postForm(url: String, fields: Map<String, String>): GatewayHttpResponse {
                requestedUrls.add(url)
                postedPayloads.add(fields)
                return GatewayHttpResponse(200, true, null, "<html>OK</html>")
            }

            override fun probeGenerate204(): Boolean = false
        }

        val client = MikrotikGatewayClient(
            resolver,
            FakeNetworkEnvironment(activeGateway = "192.168.88.1", transport = transport)
        )
        val result = client.login("99887766", customGateway = "")

        assertTrue(result.success)
        assertTrue(requestedUrls.all { it.startsWith("http://192.168.88.1/") })
        assertEquals(1, postedPayloads.size)
        // Password sent must be a 32-char MD5 hex string
        assertEquals(32, postedPayloads[0]["password"]?.length)
    }

    private class FakeNetworkEnvironment(
        private val wifiConnected: Boolean = true,
        private val vpnActive: Boolean = false,
        private val activeGateway: String = "10.0.0.1",
        private val transport: GatewayHttpTransport?
    ) : NetworkEnvironment {
        override fun isWifiConnected(): Boolean = wifiConnected
        override fun isVpnActive(): Boolean = vpnActive
        override fun getActiveGatewayIp(): String = activeGateway
        override fun createScopedTransport(): GatewayHttpTransport? = transport
    }
}

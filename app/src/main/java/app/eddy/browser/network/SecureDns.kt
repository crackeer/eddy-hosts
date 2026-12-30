package app.eddy.browser.network

import android.os.SystemClock
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import app.eddy.browser.data.models.DnsServer
import app.eddy.browser.util.UrlUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * DNS over HTTPS for Eddy alone. WebView has no DNS setting, but a SOCKS5 proxy is handed host names unresolved,
 * so Eddy's traffic goes through an in-process [SocksRelay] that looks names up with the chosen server.
 */
object SecureDns {
    private class Cached(val addresses: List<InetAddress>, val expires: Long)

    @Volatile private var server = DnsServer.SYSTEM
    /** Host mappings, or null until the app container attaches them. */
    @Volatile private var hosts: HostMappings? = null
    /** Null when the loopback relay could not be started, in which case Eddy browses without mappings. */
    private val relay: SocksRelay? by lazy {
        runCatching { SocksRelay(::resolve) }
            .onFailure { Log.e(TAG, "could not start the host relay", it) }
            .getOrNull()
    }
    private val cache = ConcurrentHashMap<String, Cached>()
    /** Serialises proxy switching, so a settings change and a reload cannot interleave a set and a clear. */
    private val switching = Mutex()
    /** Whether WebView is currently pointed at the relay; kept so a no-op change costs nothing. */
    @Volatile private var overriding = false

    // A saved host mapping needs the relay just as much as a DNS server does: it is the only way to give
    // WebView an address other than the one DNS returns.
    val active: Boolean get() = relay != null && (server != DnsServer.SYSTEM || hosts?.active == true)
    val supported: Boolean
        get() = runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE) }.getOrDefault(false)

    fun attach(mappings: HostMappings) {
        hosts = mappings
    }

    /** Covers Eddy's own requests (suggestions, icons, lists, downloads), which follow the JVM's proxy properties. */
    fun use(choice: DnsServer) {
        server = choice
        cache.clear()
        useProxyForOwnRequests()
    }

    private fun useProxyForOwnRequests() {
        val port = relay?.port
        if (active && port != null) {
            System.setProperty("socksProxyPort", port.toString())
            System.setProperty("socksProxyHost", "127.0.0.1")
        } else {
            System.clearProperty("socksProxyHost")
            System.clearProperty("socksProxyPort")
        }
    }

    /** [use], plus web pages. Returns once WebView has switched, so no page loads over the previous DNS. */
    suspend fun apply(choice: DnsServer) {
        switching.withLock {
            server = choice
            cache.clear()
            useProxyForOwnRequests()
            val port = relay?.port ?: return@withLock
            if (!supported) return@withLock
            val want = active
            if (want == overriding) return@withLock
            try {
                suspendCancellableCoroutine { done ->
                    val resume = Runnable { if (done.isActive) done.resume(Unit) }
                    if (want) {
                        val config = ProxyConfig.Builder().addProxyRule("socks://127.0.0.1:$port").build()
                        ProxyController.getInstance().setProxyOverride(config, Runnable::run) {
                            overriding = true
                            resume.run()
                        }
                    } else {
                        ProxyController.getInstance().clearProxyOverride(Runnable::run) {
                            overriding = false
                            resume.run()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // WebView unavailable or still starting: keep browsing, the next change tries again.
                Log.e(TAG, "could not switch WebView to the host relay", e)
            }
        }
    }

    /** True when the chosen server's last answer for [host] was that it has no address. */
    fun isUnknown(host: String): Boolean = cache[host]?.addresses?.isEmpty() == true

    private fun resolve(host: String, port: Int): List<InetAddress> {
        val name = host.trim()
        if (name.isEmpty()) throw UnknownHostException("empty host name")
        // A saved mapping wins over every DNS server, exactly like a line in /etc/hosts.
        val mapped = try {
            hosts?.addressFor(name, port)
        } catch (e: Exception) {
            // A mapping that is not an address must not break the page: report it and let DNS answer.
            Log.e(TAG, "host mapping for $name:$port is unusable, falling back to DNS", e)
            null
        }
        if (mapped != null) {
            Log.d(TAG, "$name:$port -> ${mapped.hostAddress} (host mapping)")
            return listOf(mapped)
        }
        // IP literals need no lookup, and only the local network knows its own names.
        val local = ':' in name || name.lastOrNull()?.isDigit() == true || UrlUtils.isLocalHost("http://$name")
        // Without Secure DNS the system resolver answers, exactly as it did before mappings existed.
        if (!active || local || server == DnsServer.SYSTEM) return systemAddresses(name)
        cache[host]?.takeIf { it.expires > SystemClock.elapsedRealtime() }?.let { return it.addresses.ifEmpty { throw UnknownHostException(host) } }
        // shortcut: IPv6 only when a site has no IPv4; race both if IPv6-only networks without NAT64 matter.
        val found = query(host, "A", 1) ?: query(host, "AAAA", 28) ?: Cached(emptyList(), SystemClock.elapsedRealtime() + 5_000)
        if (cache.size > 1000) cache.clear()
        cache[host] = found
        return found.addresses.ifEmpty { throw UnknownHostException(host) }
    }

    private fun systemAddresses(host: String): List<InetAddress> = try {
        InetAddress.getAllByName(host).toList()
    } catch (e: UnknownHostException) {
        Log.d(TAG, "no address for $host")
        throw e
    }

    private fun query(host: String, type: String, code: Int): Cached? {
        val url = URL("${server.url ?: return null}?name=${URLEncoder.encode(host, "UTF-8")}&type=$type")
        val conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.setRequestProperty("Accept", "application/dns-json")
        val json = try {
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (e: JSONException) {
            throw IOException(e)
        }
        val answers = json.optJSONArray("Answer") ?: return null
        val records = (0 until answers.length()).map(answers::getJSONObject).filter { it.optInt("type") == code }
        // Filtering servers answer 0.0.0.0 for blocked names, which would connect to this device.
        val addresses = records.map { InetAddress.getByName(it.getString("data")) }.filterNot { it.isAnyLocalAddress }
        if (addresses.isEmpty()) return null
        return Cached(addresses, SystemClock.elapsedRealtime() + records.minOf { it.optLong("TTL") } * 1000)
    }

    private const val TAG = "EddyHosts"
}

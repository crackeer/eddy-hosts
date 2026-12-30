package app.eddy.browser

import app.eddy.browser.network.HostRule
import app.eddy.browser.network.SocksRelay
import app.eddy.browser.network.ipFor
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * End-to-end check of the pieces a host mapping is built from: the relay asks the rules which address to use, the
 * connection lands on that address, and the HTTP request the server sees still carries the domain in its Host header.
 * This is the same path a page takes through SecureDns and SocksRelay, without WebView.
 */
class HostMappingRelayTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val rules = listOf(HostRule("demo.internal", "127.0.0.1"))

    private val relay = SocksRelay { host, port ->
        val mapped = rules.ipFor(host, port) ?: throw UnknownHostException(host)
        listOf(InetAddress.getByName(mapped))
    }

    @Test fun mappedDomainReachesTheTargetIpWithoutTouchingTheHostHeader() {
        ServerSocket(0, 1, loopback).use { site ->
            val seenHost = CompletableFuture<String>()
            thread(isDaemon = true) {
                site.accept().use { server ->
                    val reader = BufferedReader(InputStreamReader(server.getInputStream(), Charsets.US_ASCII))
                    var host: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Host:", ignoreCase = true)) host = line.substringAfter(':').trim()
                    }
                    seenHost.complete(host.orEmpty())
                    server.getOutputStream().apply {
                        write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        flush()
                    }
                }
            }
            val port = site.localPort
            Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, relay.port))).use { client ->
                client.soTimeout = 5_000
                // Unresolved on purpose: the relay is the only thing that turns the name into an address.
                client.connect(InetSocketAddress.createUnresolved("demo.internal", port), 5_000)
                client.getOutputStream().apply {
                    write("GET / HTTP/1.1\r\nHost: demo.internal:$port\r\nConnection: close\r\n\r\n".toByteArray())
                    flush()
                }
                client.getInputStream().readBytes()
            }
            assertEquals("demo.internal:$port", seenHost.get(5, TimeUnit.SECONDS))
        }
    }
}

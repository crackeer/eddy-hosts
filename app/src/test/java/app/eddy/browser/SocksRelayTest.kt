package app.eddy.browser

import app.eddy.browser.network.SocksRelay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.UnknownHostException
import kotlin.concurrent.thread

class SocksRelayTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val asked = mutableListOf<Pair<String, Int>>()
    private val relay = SocksRelay { host, port ->
        asked += host to port
        if (host == "site.test") listOf(loopback) else throw UnknownHostException(host)
    }

    private fun connect(host: String, port: Int) =
        Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, relay.port))).apply {
            soTimeout = 5_000
            connect(InetSocketAddress.createUnresolved(host, port), 5_000)
        }

    @Test fun resolvesTheNameItselfAndForwardsBothWays() {
        ServerSocket(0, 1, loopback).use { site ->
            // Answers only after the client's end of stream, so this also covers half-closed connections.
            thread(isDaemon = true) { site.accept().use { s -> s.getOutputStream().write(s.getInputStream().readBytes().reversedArray()) } }
            connect("site.test", site.localPort).use { s ->
                s.getOutputStream().write("abc".toByteArray())
                s.shutdownOutput()
                assertEquals("cba", String(s.getInputStream().readBytes()))
            }
            // The port reaches the resolver too, so a mapping can be limited to one port.
            assertEquals(listOf("site.test" to site.localPort), asked)
        }
    }

    @Test fun unknownNameFailsTheConnection() {
        assertThrows(SocketException::class.java) { connect("missing.test", 80) }
    }

    @Test fun aBrokenResolverFailsOneConnectionAndTheRelayKeepsWorking() {
        val exploding = SocksRelay { _, _ -> throw IllegalStateException("mapping is broken") }
        val client = Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, exploding.port))).apply { soTimeout = 5_000 }
        client.use {
            assertThrows(SocketException::class.java) {
                it.connect(InetSocketAddress.createUnresolved("anything.test", 80), 5_000)
            }
        }
        // The relay thread survived the failure and still answers: an exception must never take the app down.
        ServerSocket(0, 1, loopback).use { site ->
            thread(isDaemon = true) { site.accept().use { s -> s.getOutputStream().write("ok".toByteArray()) } }
            Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, relay.port))).use { client2 ->
                client2.soTimeout = 5_000
                client2.connect(InetSocketAddress.createUnresolved("site.test", site.localPort), 5_000)
                assertEquals("ok", String(client2.getInputStream().readBytes()))
            }
        }
    }

    @Test fun portZeroIsRefusedInsteadOfDiallingSomethingArbitrary() {
        assertThrows(SocketException::class.java) { connect("site.test", 0) }
    }
}

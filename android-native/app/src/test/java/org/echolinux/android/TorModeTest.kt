package org.echolinux.android

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

/** The .onion relays are reachable only in Tor mode. */
class TorModeTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun onlyTheOnionRelaysMayUseCleartext() {
        val xml = File("src/main/res/xml/network_security.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml)
        fun all(name: String) =
            doc.getElementsByTagName(name).let { list ->
                (0 until list.length).map { list.item(it) as Element }
            }
        val base = all("base-config").single()
        assertEquals("false", base.getAttribute("cleartextTrafficPermitted"))
        val exception = all("domain-config").single()
        assertEquals("true", exception.getAttribute("cleartextTrafficPermitted"))
        assertEquals(Wire.onions, all("domain").map { it.textContent })
        assertTrue(all("domain").all { it.getAttribute("includeSubdomains") == "false" })
        assertTrue(all("trust-anchors").isEmpty() && all("debug-overrides").isEmpty())
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue("android:networkSecurityConfig=\"@xml/network_security\"" in manifest)

        // The native library has the same list and refuses everything else.
        val rust = File("../../src/tor/src/streams.rs").readText()
        val list = rust.substringAfter("const ONION_RELAYS").substringBefore("];")
        val hosts = Regex("\"([^\"]+)\"").findAll(list).map { it.groupValues[1] }
        assertEquals(Wire.onions, hosts.toList())
    }

    private fun failure(client: OkHttpClient, url: String): String? {
        val call = client.newCall(Request.Builder().url(url).build())
        return runCatching { call.execute().close() }.exceptionOrNull()?.message
    }

    @Test
    fun onionNamesNeverReachTheSystemResolver() {
        val asked = CopyOnWriteArrayList<String>()
        val dns = Dns { host ->
            asked += host
            throw IOException("Recorded")
        }
        val client = httpClient().newBuilder().dns(dns).build()
        for (host in Wire.onions + "example.onion" + "Example.ONION.") {
            for (scheme in listOf("http", "https"))
                assertEquals("Unknown .onion address", failure(client, "$scheme://$host/"))
            val failed = LinkedBlockingQueue<String>()
            val listener =
                object : WebSocketListener() {
                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: okhttp3.Response?,
                    ) {
                        failed += t.message.orEmpty()
                    }
                }
            client.newWebSocket(Request.Builder().url("ws://$host").build(), listener)
            assertEquals("Unknown .onion address", failed.poll(5, TimeUnit.SECONDS))
        }
        assertEquals(emptyList<String>(), asked.toList())
        assertEquals("Recorded", failure(client, "https://relay.invalid/"))
        assertEquals(listOf("relay.invalid"), asked.toList())
    }

    @Test
    fun torOpensOnionRelaysOnlyOnTheirPort() {
        ServerSocket(0, 4, loopback).use { server ->
            val tor = FakeTor(server.localPort)
            val route = ArtiSockets(tor, tor.start("unused").session)
            val client = httpClient(route)
            val known = Wire.onions.first()
            for (url in
                listOf(
                    "https://$known/",
                    "http://$known:443/",
                    "http://$known:8080/",
                    "http://www.$known/",
                    "http://$known./",
                    "http://example.onion/",
                    "https://example.onion/",
                ))
                assertEquals(url, "Unknown .onion address", failure(client, url))
            // Other names have no exception for port 80.
            assertEquals("Invalid Tor destination", failure(client, "http://relay.invalid/"))
            assertEquals(0, tor.opened.size)

            // The sockets check it as well.
            assertTrue(runCatching { route.lookup("example.onion") }.isFailure)
            fun connect(host: String, port: Int) =
                runCatching {
                    route.createSocket().use {
                        it.connect(InetSocketAddress(route.lookup(host).single(), port), 1000)
                    }
                }
            for (host in Wire.onions) {
                for (port in listOf(443, 81)) assertTrue(connect(host, port).isFailure)
                assertTrue(connect(host, 80).isSuccess)
            }
            assertTrue(connect("nostr.girino.org", 80).isFailure)
            assertEquals(Wire.onions.map { it to 80 }, tor.opened.toList())
        }
    }
}

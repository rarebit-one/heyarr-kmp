package one.rarebit.heyarr.desktop

import com.sun.net.httpserver.HttpServer
import one.rarebit.heyarr.desktop.cast.BridgeClient
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class BridgeClientTest {
    @Test
    fun localEndpointValidation() {
        val connected = { _: java.net.Inet4Address -> true }
        assertEquals("http://192.168.1.1:8798", BridgeClient.validateEndpoint("http://192.168.1.1:8798/", connected))
        for (url in listOf(
            "http://example.com:8798",
            "http://8.8.8.8:8798",
            "http://127.0.0.1:8798",
            "http://user@192.168.1.1:8798",
            "http://192.168.1.1:8798/path",
            "http://192.168.1.1:8798?x=y",
            "ftp://192.168.1.1:8798",
        )) {
            assertFails { BridgeClient.validateEndpoint(url, connected) }
        }
        assertFails { BridgeClient.validateEndpoint("http://192.168.1.1:8798") { false } }
    }

    @Test
    fun discoversPlaysControlsAndReadsStatus() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seen = mutableListOf<Triple<String, String, String>>()
        server.createContext("/api/") { exchange ->
            val request = exchange.requestBody.bufferedReader().readText()
            seen += Triple(exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"), request)
            val response = when (exchange.requestURI.path) {
                "/api/targets" -> """{"targets":[{"key":"cast:one","name":"TV","protocol":"cast"}]}"""

                "/api/status" ->
                    """{"protocol":"cast","state":"PLAYING","position_seconds":25.5,""" +
                        """"duration_seconds":100,"can_seek":true}"""

                else -> """{"ok":true}"""
            }.toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val bridge = BridgeClient({ base }, { "test-key" }, { it })
            val target = bridge.discover().single()
            bridge.play(target, "asset-1", "Episode", 80.5)
            assertEquals(target, bridge.selected)
            assertEquals(25.5, bridge.refresh().position)
            assertTrue(bridge.status!!.canSeek)
            bridge.control("seek", 32.0)
            assertEquals(
                listOf("/api/targets", "/api/play", "/api/status", "/api/control", "/api/status"),
                seen.map {
                    it.first
                },
            )
            assertTrue(seen.all { it.second == "Bearer test-key" })
            assertTrue(seen[1].third.contains("\"asset\":\"asset-1\""))
            assertTrue(seen[1].third.contains("\"start_seconds\":80.5"))
            assertTrue(seen[3].third.contains("\"seconds\":32.0"))
            bridge.clear()
            assertTrue(bridge.devices.isEmpty())
            assertEquals(null, bridge.status)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun missingSeekCapabilityDefaultsToFalseAndErrorsAreVisible() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/status") { exchange ->
            val response = """{"protocol":"dlna","state":"PLAYING","duration_seconds":100}""".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.createContext("/api/control") { exchange ->
            val response = """{"error":"Receiver cannot seek"}""".toByteArray()
            exchange.sendResponseHeaders(502, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val bridge = BridgeClient({ base }, { "test-key" }, { it })
            assertEquals(false, bridge.refresh().canSeek)
            assertEquals("Receiver cannot seek", assertFails { bridge.control("seek", 30.0) }.message)
            assertFails { bridge.control("seek", Double.NaN) }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun dlnaStartsAtBeginningAndRequestsSameTargetReplacement() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var playBody = ""
        server.createContext("/api/targets") { exchange ->
            val data = """{"targets":[{"key":"dlna:one","name":"TV","protocol":"dlna"}]}""".toByteArray()
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
        }
        server.createContext("/api/play") { exchange ->
            playBody = exchange.requestBody.bufferedReader().readText()
            val data = "{}".toByteArray()
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val bridge = BridgeClient({ base }, { "test-key" }, { it })
            bridge.play(bridge.discover().single(), "asset", "Episode", 100.0)
            assertTrue(playBody.contains("\"start_seconds\":0.0"))
            assertTrue(playBody.contains("\"replace_same_target\":true"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun oldBridgeRejectingNewFieldsRetriesWithoutReplacing() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val bodies = mutableListOf<String>()
        server.createContext("/api/targets") { exchange ->
            val data = """{"targets":[{"key":"dlna:one","name":"TV","protocol":"dlna"}]}""".toByteArray()
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
        }
        server.createContext("/api/play") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            bodies.add(body)
            val rejected = body.contains("replace_same_target") || body.contains("start_seconds")
            val data = if (rejected) "invalid request".toByteArray() else "{}".toByteArray()
            exchange.sendResponseHeaders(if (rejected) 400 else 200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val bridge = BridgeClient({ base }, { "test-key" }, { it })
            bridge.play(bridge.discover().single(), "asset", "Episode", 30.0)
            assertEquals(3, bodies.size)
            assertTrue(!bodies.last().contains("replace_same_target"))
            assertTrue(!bodies.last().contains("start_seconds"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun doesNotFollowRedirectWithKey() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var followed = false
        server.createContext("/api/targets") { exchange ->
            exchange.responseHeaders.add("Location", "/other")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/other") { exchange ->
            followed = true
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            assertFails { BridgeClient({ base }, { "key" }, { it }).discover() }
            assertEquals(false, followed)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun failedDiscoveryClearsStaleTargets() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var available = true
        server.createContext("/api/targets") { exchange ->
            if (available) {
                val response = """{"targets":[{"key":"dlna:one","name":"TV","protocol":"dlna"}]}""".toByteArray()
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            } else {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val bridge = BridgeClient({ base }, { "test-key" }, { it })
            assertEquals(1, bridge.discover().size)
            available = false
            assertFails { bridge.discover() }
            assertTrue(bridge.devices.isEmpty())
        } finally {
            server.stop(0)
        }
    }
}

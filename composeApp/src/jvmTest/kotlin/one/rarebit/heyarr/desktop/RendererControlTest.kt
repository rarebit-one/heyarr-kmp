package one.rarebit.heyarr.desktop

import one.rarebit.heyarr.core.mcp.SsdpScanner
import one.rarebit.heyarr.desktop.heyarr.CastResult
import one.rarebit.heyarr.desktop.heyarr.HeyarrApi
import one.rarebit.heyarr.desktop.heyarr.McpResult
import one.rarebit.spaces.core.auth.Credential
import one.rarebit.spaces.core.net.HttpResponse
import one.rarebit.spaces.core.net.HttpTransport
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RendererControlTest {
    private val base = "https://node.example"
    private val udn = "uuid:a b+c"
    private val path = "$base/api/v1/renderers/uuid%3Aa%20b%2Bc"
    private val requests = mutableListOf<Pair<String, String?>>()
    private var answer = HttpResponse(
        200,
        """{"state":"PLAYING","playing":true,"elapsed_seconds":13,"duration_seconds":91,""" +
            """"renderer":{"udn":"uuid:a b+c","name":"TV"}}""",
    )
    private val transport = object : HttpTransport {
        override fun get(url: String, headers: Map<String, String>): HttpResponse {
            requests += url to null
            return answer
        }

        override fun post(
            url: String,
            body: String?,
            contentType: String?,
            headers: Map<String, String>,
        ): HttpResponse {
            requests += url to body
            if (answer.status == 0) throw IOException("unreachable")
            return answer
        }
    }
    private val api = HeyarrApi(transport, base, Credential.Guest)

    @Test
    fun guestUsesTheSameEncodedIdForPlayPollingAndControls() {
        assertIs<CastResult.Success>(api.playHere("asset", "TV", udn, forceDirect = true))
        assertEquals(13L, api.playbackStatus(udn).getOrNull()?.elapsedSeconds)
        for (action in listOf("pause", "resume", "stop")) {
            assertEquals(91L, api.control(udn, action).getOrNull()?.durationSeconds)
        }
        api.control(udn, "seek", 2.5)
        assertEquals(
            listOf(
                "$path/play" to """{"asset_id":"asset"}""",
                "$path/status" to null,
                "$path/pause" to "{}",
                "$path/resume" to "{}",
                "$path/stop" to "{}",
                "$path/seek" to """{"seconds":2.5}""",
            ),
            requests,
        )
    }

    @Test
    fun guestDoesNotRegisterDevicesOrRetryPlayByName() {
        answer = HttpResponse(200, """{"renderers":[{"name":"TV","udn":"a"},{"name":"TV","udn":"b"}]}""")
        val devices = api.renderers(
            scanner = object : SsdpScanner {
                override fun scan() = error("Guest should not scan")
            },
        )
        answer = HttpResponse(0, "")
        val selected = devices.renderers.last()
        assertIs<CastResult.Refused>(api.playHere("asset", selected.name, selected.udn))
        assertEquals(listOf("$base/api/v1/renderers", "$base/api/v1/renderers/b/play"), requests.map { it.first })
    }

    @Test
    fun guestDenialKeepsTheNodeReasonAndExplainsPermission() {
        answer = HttpResponse(403, """{"title":"Forbidden","detail":"Not your session"}""")
        val denial = assertIs<McpResult.Refused>(api.control(udn, "stop"))
        assertEquals("renderers/stop", denial.tool)
        assertEquals(403, denial.code)
        assertTrue("Not your session" in denial.message)
        assertTrue("Guest casting" in denial.message)
        val play = assertIs<CastResult.Refused>(api.playHere("asset", "TV", udn))
        assertTrue("Guest casting" in play.message)
        assertEquals(2, requests.size)
    }

    @Test
    fun invalidControlsNeverReachTheNode() {
        assertFails { api.control(udn, "seek", -1.0) }
        assertFails { api.control(udn, "seek", Double.NaN) }
        assertFails { api.control(udn, "seek") }
        assertFails { api.control(udn, "play") }
        assertTrue(requests.isEmpty())
    }
}

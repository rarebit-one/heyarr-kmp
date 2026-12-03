package one.rarebit.heyarr.desktop.hw

// SCRATCH hardware harness — never commit. Runs only with HW_CAST=1.
import one.rarebit.heyarr.desktop.cast.CastDevice
import one.rarebit.heyarr.desktop.cast.CastManager
import one.rarebit.heyarr.core.auth.Credential
import one.rarebit.heyarr.desktop.heyarr.HeyarrApi
import one.rarebit.heyarr.core.net.HttpResponse
import one.rarebit.heyarr.core.net.HttpTransport
import one.rarebit.heyarr.desktop.power.SleepInhibitor
import java.io.File
import java.net.Inet4Address
import java.net.URI
import kotlin.test.Test

class HardwareCastHarness {
    private val out = File(System.getProperty("user.home"), ".cache/heyarr-hwtest/harness.log")
    private val t0 = System.currentTimeMillis()
    private fun log(msg: String) {
        val line = "%6.1f %s".format((System.currentTimeMillis() - t0) / 1000.0, msg)
        out.appendText(line + "\n"); println(line)
    }
    private fun sh(vararg cmd: String): String = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        .let { p -> p.inputStream.bufferedReader().readText().also { p.waitFor() } }.trim()
    private fun remote(vararg args: String) = log("REMOTE ${args.joinToString(" ")}\n" +
        sh(System.getProperty("user.home") + "/.cache/castcli-venv/bin/python", "-I",
            System.getProperty("user.home") + "/.cache/heyarr-hwtest/bin/remote.py", *args))
    private fun ctl(cmd: String) { URI("http://127.0.0.1:18777/ctl/$cmd").toURL().readText(); log("FAKENODE $cmd") }

    private fun watchFor(m: CastManager, seconds: Int, tag: String) {
        repeat(seconds) {
            Thread.sleep(1000)
            val s = m.status
            log("[$tag] state=${s?.state} pos=${"%.1f".format(s?.position ?: -1.0)} dur=${s?.duration} " +
                "recovery=${m.recovery} error=${m.error} casting=${m.castingTo}")
        }
    }

    @Test
    fun run() {
        if (System.getenv("HW_CAST") != "1") return
        out.writeText("")
        val api = HeyarrApi(object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>) = HttpResponse(404, "")
            override fun post(url: String, body: String?, contentType: String?, headers: Map<String, String>) =
                HttpResponse(200, """{"mode":"stream","mime":"video/mp4","url":"/api/v1/playback/stream/cap","source":{"duration_seconds":5400}}""")
        }, "https://example.invalid", Credential.Guest)
        val tv = CastDevice("ecf2937c2fa1da2d5abf0070ef867bf7", "Kogan G7",
            Inet4Address.getByName(System.getenv("TV_IP") ?: "192.168.48.165") as Inet4Address, 8009)
        val scenario = (System.getenv("HW_SCENARIO") ?: "all").split(",")
        CastManager({ "http://127.0.0.1:18777/stream" }, inhibitor = SleepInhibitor.system()).use { m ->
            for (step in (System.getenv("HW_STEPS") ?: "play").split(",")) when (step) {
                "play" -> { log("PLAY"); m.play(tv, api, "asset", "Heyarr HW test"); watchFor(m, 12, "play"); remote("status")
                    log("INHIBIT " + sh("sh", "-c", "systemd-inhibit --list --no-pager | grep -i heyarr || echo none")) }
                "scrub" -> { log("APP SEEK 3000"); m.control("seek", 3000.0); watchFor(m, 10, "scrub"); remote("status") }
                "remote" -> { remote("seek_rel", "-30"); watchFor(m, 8, "back30"); remote("seek_rel", "900"); watchFor(m, 15, "fwd900") }
                "cut" -> { ctl("cut"); watchFor(m, 20, "cut"); remote("status") }
                "stall" -> { ctl("stall"); watchFor(m, 75, "stall"); ctl("resume"); watchFor(m, 20, "after-stall"); remote("status") }
                "stop" -> { remote("stop"); watchFor(m, 15, "user-stop")
                    log("INHIBIT after stop " + sh("sh", "-c", "systemd-inhibit --list --no-pager | grep -i heyarr || echo none")) }
            }
            log("DONE")
        }
        remote("quit")
    }
}

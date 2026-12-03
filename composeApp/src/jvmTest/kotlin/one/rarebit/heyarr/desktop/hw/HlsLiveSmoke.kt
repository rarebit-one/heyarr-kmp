package one.rarebit.heyarr.desktop.hw

// SCRATCH live smoke test, never commit. Runs only with HLS_SMOKE=1. Never prints credentials or capability URLs.
import one.rarebit.heyarr.desktop.device.DesktopDeviceEnroller
import one.rarebit.heyarr.desktop.device.DesktopDeviceKeyring
import one.rarebit.heyarr.desktop.heyarr.HeyarrApi
import one.rarebit.heyarr.desktop.net.JdkHttpTransport
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.test.Test

class HlsLiveSmoke {
    @Test
    fun run() {
        if (System.getenv("HLS_SMOKE") != "1") return
        val out = File(System.getProperty("user.home"), ".cache/heyarr-hwtest/hls-live").apply { mkdirs() }
        val log = File(out, "smoke.log").apply { writeText("") }
        fun say(s: String) { log.appendText(s + "\n"); println(s) }
        val cred = DesktopDeviceEnroller(DesktopDeviceKeyring()).enrolled()
        say("device credential: ${if (cred != null) "present" else "MISSING (not enrolled or keychain locked)"}")
        val api = HeyarrApi(JdkHttpTransport(), "https://heyarr.br.thesim.family:7777", cred ?: error("no credential"))
        val t0 = System.nanoTime()
        val plan = api.playbackTarget("01a1ec22-4d39-7858-931b-f77f76669181",
            "blake3:509194b39350b0e5f965db3e9edc2b6872de8e07780076000b14123aa3dc1808", strict = true)
        say("plan in ${(System.nanoTime() - t0) / 1_000_000} ms: mime=${plan.mime} duration=${plan.durationSeconds} stream=${plan.streamBaseUrl != null} hls=${plan.hlsUrl != null}")
        val hls = plan.hlsUrl ?: error("no hls_url in plan")
        say("hls path shape: " + URI(hls).path.replace(Regex("/render/hls/[^/]+/"), "/render/hls/<capability>/"))
        val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
        fun get(url: String, file: String?): HttpResponse<ByteArray> {
            val s = System.nanoTime()
            val r = http.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(120)).GET().build(), HttpResponse.BodyHandlers.ofByteArray())
            say("GET ${file ?: "playlist"} -> ${r.statusCode()} ${r.body().size} bytes in ${(System.nanoTime() - s) / 1_000_000} ms, cors=${r.headers().firstValue("access-control-allow-origin").orElse("-")}")
            if (file != null) File(out, file).writeBytes(r.body())
            return r
        }
        val playlist = String(get(hls, null).body())
        File(out, "index.m3u8").writeText(playlist.replace(Regex("[A-Za-z0-9_-]{40,}"), "<cap>"))
        val segs = playlist.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        val total = Regex("#EXTINF:([0-9.]+)").findAll(playlist).sumOf { it.groupValues[1].toDouble() }
        val map = Regex("#EXT-X-MAP:URI=\"([^\"]+)\"").find(playlist)?.groupValues?.get(1)
        say("playlist: ${segs.size} segments, total ${"%.1f".format(total)} s, map=${map != null}, type=${Regex("#EXT-X-PLAYLIST-TYPE:(\\w+)").find(playlist)?.groupValues?.get(1)}")
        val base = URI(hls)
        get(base.resolve(map ?: "init.mp4").toString(), "init.mp4")
        val mid = segs[segs.size / 2]
        say("fetching mid-film segment index ${segs.size / 2} of ${segs.size}")
        get(base.resolve(mid).toString(), "mid.m4s")
        get(base.resolve(segs[segs.size / 2 + 1]).toString(), "mid1.m4s")
    }
}

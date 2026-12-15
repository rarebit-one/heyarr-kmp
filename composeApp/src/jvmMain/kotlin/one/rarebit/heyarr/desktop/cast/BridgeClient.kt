package one.rarebit.heyarr.desktop.cast

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import one.rarebit.spaces.core.net.JsonScan
import one.rarebit.spaces.core.net.JsonWrite
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Proxy
import java.net.URI

internal data class BridgeTarget(val key: String, val name: String, val protocol: String)
private class BridgeRequestException(val code: Int, message: String) : IllegalStateException(message)
internal data class BridgeStatus(
    val state: String,
    val protocol: String,
    val position: Double,
    val duration: Double,
    val canSeek: Boolean,
)

/** Explicitly configured local bridge. Never follow redirects or use a configured proxy for its bearer. */
@Suppress("MagicNumber") // HTTP timeouts, status codes, IPv4 bit widths and masks.
internal class BridgeClient(
    private val endpoint: () -> String,
    private val accessKey: () -> String,
    private val validate: (String) -> String = { validateEndpoint(it) },
) {
    var devices by mutableStateOf<List<BridgeTarget>>(emptyList())
        private set
    var selected by mutableStateOf<BridgeTarget?>(null)
        private set
    var status by mutableStateOf<BridgeStatus?>(null)
        private set

    fun discover(): List<BridgeTarget> {
        // A failed refresh must not leave stale receivers available for selection.
        devices = emptyList()
        if (endpoint().isBlank() || accessKey().isBlank()) {
            return devices
        }
        val json = request("targets")
        devices = JsonScan.objectsOf(json, listOf("targets")).mapNotNull { item ->
            val key = JsonScan.stringField(item, "key") ?: return@mapNotNull null
            val name = JsonScan.stringField(item, "name") ?: return@mapNotNull null
            val protocol = JsonScan.stringField(item, "protocol") ?: return@mapNotNull null
            BridgeTarget(key, name, protocol)
        }
        return devices
    }

    fun play(device: BridgeTarget, assetId: String, title: String, startSeconds: Double = 0.0) {
        require(device in devices) { "Search for the TV again" }
        require(assetId.isNotBlank()) { "This item has no playable asset" }
        require(startSeconds.isFinite() && startSeconds >= 0) { "Invalid starting position" }
        val start = if (device.protocol == "dlna") 0.0 else startSeconds
        val body = mapOf(
            "target" to device.key,
            "asset" to assetId,
            "title" to title,
            "start_seconds" to start,
            "replace_same_target" to true,
        )
        try {
            request("play", body)
        } catch (e: BridgeRequestException) {
            // Older bridges reject unknown fields before changing playback. They cannot
            // safely replace a session, so retry without the replacement request.
            if (e.code != 400) throw e
            try {
                request("play", body - "replace_same_target")
            } catch (old: BridgeRequestException) {
                if (old.code != 400 || start != 0.0) throw old
                request("play", body - "replace_same_target" - "start_seconds")
            }
        }
        selected = device
    }

    fun refresh(): BridgeStatus {
        val body = request("status")
        return BridgeStatus(
            JsonScan.stringField(body, "state").orEmpty(),
            JsonScan.stringField(body, "protocol").orEmpty(),
            JsonScan.doubleField(body, "position_seconds") ?: 0.0,
            JsonScan.doubleField(body, "duration_seconds") ?: 0.0,
            JsonScan.boolField(body, "can_seek") ?: false,
        ).also { status = it }
    }

    fun control(action: String, seconds: Double? = null) {
        require(action in listOf("pause", "resume", "stop", "seek"))
        if (action == "seek") {
            require(seconds != null && seconds.isFinite() && seconds >= 0) { "Invalid seek position" }
        }
        request("control", mapOf("action" to action, "seconds" to seconds))
        refresh()
    }

    fun clear() {
        devices = emptyList()
        selected = null
        status = null
    }

    private fun request(path: String, body: Map<String, Any?>? = null): String {
        val base = validate(endpoint())
        val key = accessKey().trim()
        require(key.isNotEmpty() && !key.contains('\r') && !key.contains('\n')) { "Bridge access key is required" }
        val c = URI("$base/api/$path").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 5000
        // DLNA status may require three consecutive receiver requests, each with
        // its own timeout. Leave enough time for the bridge to report its result.
        c.readTimeout = if (path == "play") 180_000 else 30_000
        c.setRequestProperty("Authorization", "Bearer $key")
        try {
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(JsonWrite.obj(body).toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            if (code !in 200..299) throw BridgeRequestException(code, bridgeError(c, code))
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun bridgeError(connection: HttpURLConnection, code: Int): String {
        val body = connection.errorStream?.bufferedReader()?.use { reader ->
            val chars = CharArray(4096)
            val count = reader.read(chars)
            if (count > 0) String(chars, 0, count) else ""
        }
        return body?.let { JsonScan.stringField(it, "error") }
            ?.takeIf { it.isNotBlank() && it.length <= 300 }
            ?: "Bridge request failed ($code)"
    }

    companion object {
        /** Require a numeric private address on a directly connected IPv4 subnet. */
        internal fun validateEndpoint(
            value: String,
            connected: (Inet4Address) -> Boolean = ::directlyConnected,
        ): String {
            val uri = URI(value.trim())
            require(
                uri.scheme in listOf("http", "https") && uri.userInfo == null && uri.query == null &&
                    uri.fragment == null && (uri.path.isNullOrEmpty() || uri.path == "/") && uri.port in 1..65535 &&
                    uri.host != null && uri.host.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+")),
            ) {
                "Invalid bridge URL"
            }
            val address = java.net.InetAddress.getByName(uri.host) as? Inet4Address
                ?: error("Bridge address must be IPv4")
            require(address.isSiteLocalAddress && connected(address)) {
                "Bridge must be on a connected private network"
            }
            return "${uri.scheme}://${uri.host}:${uri.port}"
        }

        private fun directlyConnected(target: Inet4Address): Boolean = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses }
            .any { item ->
                val address = item.address as? Inet4Address ?: return@any false
                val prefix = item.networkPrefixLength.toInt()
                if (prefix !in 16..32) return@any false
                val mask = -1 shl (32 - prefix)
                fun number(bytes: ByteArray): Int = bytes.fold(0) { acc, byte -> (acc shl 8) or (byte.toInt() and 255) }
                number(address.address) and mask == number(target.address) and mask
            }
    }
}

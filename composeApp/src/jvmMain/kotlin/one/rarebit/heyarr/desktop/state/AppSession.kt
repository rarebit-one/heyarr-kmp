package one.rarebit.heyarr.desktop.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import one.rarebit.heyarr.core.auth.ClientMode
import one.rarebit.heyarr.core.auth.ProbeVerdict
import one.rarebit.heyarr.core.auth.mode
import one.rarebit.heyarr.core.discovery.DiscoveredServer
import one.rarebit.heyarr.core.discovery.MdnsResolver
import one.rarebit.heyarr.core.discovery.NoMdnsResolver
import one.rarebit.heyarr.core.discovery.NodeDiscovery
import one.rarebit.heyarr.core.heyarr.QualityProfile
import one.rarebit.heyarr.core.heyarr.QualityProfiles
import one.rarebit.heyarr.core.mcp.McpError
import one.rarebit.heyarr.core.mcp.McpRefusedException
import one.rarebit.heyarr.core.mcp.McpTransportException
import one.rarebit.heyarr.core.playback.Copies
import one.rarebit.heyarr.core.playback.CopyChoice
import one.rarebit.heyarr.core.playback.QualityPreference
import one.rarebit.heyarr.core.state.Availability
import one.rarebit.heyarr.core.state.DiscoveryAnswer
import one.rarebit.heyarr.core.state.DiscoveryBackend
import one.rarebit.heyarr.core.state.DiscoveryController
import one.rarebit.heyarr.core.state.ExternalMetadata
import one.rarebit.heyarr.core.state.LibraryIndex
import one.rarebit.heyarr.core.state.Toast
import one.rarebit.heyarr.core.state.ToastAction
import one.rarebit.heyarr.core.theme.MediaType
import one.rarebit.heyarr.desktop.cast.CastManager
import one.rarebit.heyarr.desktop.device.DesktopDeviceEnroller
import one.rarebit.heyarr.desktop.device.DesktopDeviceKeyring
import one.rarebit.heyarr.desktop.device.DevicePairingSteps
import one.rarebit.heyarr.desktop.device.PairingCoordinator
import one.rarebit.heyarr.desktop.heyarr.CastResult
import one.rarebit.heyarr.desktop.heyarr.HeyarrApi
import one.rarebit.heyarr.desktop.heyarr.McpResult
import one.rarebit.heyarr.desktop.heyarr.PlaybackTarget
import one.rarebit.heyarr.desktop.login.BearerTokenLogin
import one.rarebit.heyarr.desktop.login.DeviceEnroller
import one.rarebit.heyarr.desktop.login.DeviceLogin
import one.rarebit.heyarr.desktop.login.EnrolUpgrade
import one.rarebit.heyarr.desktop.music.Track
import one.rarebit.heyarr.desktop.open.OpenExternally
import one.rarebit.heyarr.desktop.playback.AuthenticatedMediaProxy
import one.rarebit.heyarr.desktop.playback.DesktopDisplay
import one.rarebit.heyarr.desktop.playback.LocalPresentation
import one.rarebit.heyarr.desktop.playback.Player
import one.rarebit.heyarr.desktop.power.SleepInhibitor
import one.rarebit.heyarr.desktop.settings.DesktopConfig
import one.rarebit.heyarr.desktop.settings.SettingsStore
import one.rarebit.heyarr.desktop.settings.SiteDefaults
import one.rarebit.heyarr.desktop.ui.Route
import one.rarebit.heyarr.ui.theme.Appearance
import one.rarebit.spaces.core.auth.Credential
import one.rarebit.spaces.core.net.HttpTransport

/** Whether heyarr can be reached right now — drives the offline banner. */
enum class Connection {
    UNKNOWN,
    ONLINE,
    OFFLINE,
    UNAUTHORIZED,

    /**
     * The node refused a probe that carried NO credential: it does not admit this machine as
     * a guest from where it is (outside the node's guest trusted networks, or guest access
     * off). Nothing was presented, so no token is blamed (heyarr-kmp#185).
     */
    GUEST_REFUSED,
    UNCONFIGURED,
    ;

    companion object {
        /**
         * What one liveness probe, sent in [mode], says: [status] is its HTTP status, or 0 when
         * the transport failed. A refused credential is not "offline", and a refused guest is not
         * a refused credential — the rule is `:core`'s [ProbeVerdict], shared with the phone.
         */
        fun fromProbe(status: Int, mode: ClientMode): Connection = when (ProbeVerdict.of(status, mode)) {
            ProbeVerdict.ONLINE -> ONLINE
            ProbeVerdict.OFFLINE -> OFFLINE
            ProbeVerdict.CREDENTIAL_REFUSED -> UNAUTHORIZED
            ProbeVerdict.GUEST_REFUSED -> GUEST_REFUSED
        }
    }
}

/** How long one liveness probe may take before it counts as no answer. */
private const val PROBE_TIMEOUT_MS = 6_000L

/**
 * App-wide state every screen shares: the saved connection, the [HeyarrApi] built from
 * it, connectivity, the library-status index, quality profiles, and the toast queue.
 * Plain Compose state (the org's stance for this app; a ViewModel layer comes with the
 * shared module). Network work is launched on [Dispatchers.IO] through [io].
 */
@Suppress("LongParameterList") // The existing session seam gains one explicit LAN discovery opt-in.
class AppSession(
    private val settings: SettingsStore,
    private val transport: HttpTransport,
    val player: Player,
    val openExternally: OpenExternally,
    private val scope: CoroutineScope,
    artworkLoader: ArtworkLoader? = null,
    externalMetadata: ExternalMetadata? = null,
    /** LAN mDNS browser for auto-discovery; the no-op default keeps previews/tests network-free. */
    mdns: MdnsResolver = NoMdnsResolver,
    /**
     * Turn on the REAL desktop device-enrol stack (a filesystem-backed [DesktopDeviceKeyring],
     * its [PairingCoordinator] and the device-credential enroller). Off by default so previews
     * and tests stay guest and touch no disk / no device key store; the desktop entry point
     * ([one.rarebit.heyarr.desktop.MainKt]) turns it on.
     */
    enableDeviceEnrol: Boolean = false,
    /** Real Cast and SSDP LAN browsing is opt-in; previews and tests stay off the network. */
    private val enableRendererDiscovery: Boolean = false,
    /** Times the liveness probe; previews pin it so the rail's latency reads the same on every render. */
    private val nanoClock: () -> Long = System::nanoTime,
) {
    /** This desktop's device keys (sealed signing seed + enc key + admission), or null in previews/tests. */
    val deviceKeyring: DesktopDeviceKeyring? = if (enableDeviceEnrol) DesktopDeviceKeyring() else null

    /** The device-credential enrol upgrade — real when enrolment is enabled, else inert. */
    private val enroller: DeviceEnroller =
        deviceKeyring?.let { DesktopDeviceEnroller(it) } ?: DeviceEnroller.NotEnrolled

    /** The pairing coordinator that drives "Sign in to save"; null when enrolment is disabled. */
    val pairing: PairingCoordinator? = deviceKeyring?.let { ring ->
        PairingCoordinator(
            scope,
            steps = {
                DevicePairingSteps(
                    keyring = ring,
                    nodeTransport = transport,
                    baseUrl = { config.baseUrl },
                    deviceName = { defaultDeviceName() },
                    // The register lane's fallback credential: a pasted bearer if there is one,
                    // never the device credential we are in the middle of enrolling.
                    credential = { BearerTokenLogin { config.bearerToken }.credential() },
                )
            },
        )
    }
    var config: DesktopConfig by mutableStateOf(settings.load())
        private set

    var appearance: Appearance by mutableStateOf(Appearance())

    /** Where the colours in force came from ("Omarchy · tokyo-night", "KDE Plasma"…); null under Archive. */
    var desktopColors: String? by mutableStateOf(null)

    // The "Sign in to save" enrol upgrade over the guest default: a device credential wins,
    // else a pasted bearer token, else [Credential.Guest] (no header → trusted-network guest).
    private val enrol = EnrolUpgrade(
        device = DeviceLogin(enroller),
        bearer = BearerTokenLogin { config.bearerToken },
    )

    /** The credential the client presents right now — never null; guest when nothing is enrolled. */
    val credential: Credential get() = enrol.credential()

    /** GUEST (anonymous lease) vs ENROLLED (a real credential) — drives all UI gating. */
    val mode: ClientMode get() = credential.mode()

    /** True while the client is browsing as an anonymous guest (no login). */
    val isGuest: Boolean get() = mode == ClientMode.GUEST

    /** The auto-discovery fallback chain (mDNS → DNS name → manual), off `Dispatchers.IO`. */
    private val discovery = NodeDiscovery(mdns, dnsHost = SiteDefaults.dnsHost)

    /** Resolve the server to default the connection field to, using the current saved URL as the manual fallback. */
    suspend fun discoverServer(): DiscoveredServer = withContext(Dispatchers.IO) { discovery.discover(config.baseUrl) }

    // A configured base URL always yields an API — as a guest when there is no credential —
    // so the desktop browses on a trusted network before any login.
    val api: HeyarrApi? get() = apiFor(credential)

    private fun apiFor(credential: Credential): HeyarrApi? = config.baseUrl.trim().takeIf { it.isNotEmpty() }?.let {
        HeyarrApi(
            transport,
            config.baseUrl,
            credential,
            rendererScanner = if (enableRendererDiscovery) {
                one.rarebit.heyarr.desktop.ssdp.JvmSsdpScanner()
            } else {
                object : one.rarebit.heyarr.core.mcp.SsdpScanner {
                    override fun scan(): List<one.rarebit.heyarr.core.mcp.SsdpResponse> = emptyList()
                }
            },
        )
    }

    /** Shared provider-discovery request state for Search and the standalone Discover surface. */
    val discoveryController = DiscoveryController(
        scope = scope,
        backend = { api?.let(::DesktopDiscoveryBackend) },
        onTransportFailure = ::noteTransportFailure,
        ioDispatcher = Dispatchers.IO,
    )

    /** App-wide playback: one mpv for the session, surface owned by the shell. */
    val playback = PlaybackSession()

    private val mediaProxy = lazy { AuthenticatedMediaProxy({ config.baseUrl }, { credential }) }

    /** One Cast connection survives picker and screen composition. */
    internal val cast = CastManager(
        ::mediaUrl,
        discoverDevices = if (enableRendererDiscovery) {
            { one.rarebit.heyarr.desktop.cast.CastDiscovery().discover() }
        } else {
            { emptyList() }
        },
        // Previews and fixture sessions never cast; a real one keeps the machine awake while
        // it relays a playing film (heyarr-kmp#248).
        inhibitor = if (enableRendererDiscovery) SleepInhibitor.system() else SleepInhibitor.NONE,
    )

    init {
        // The local player defers to a Cast of the same film rather than streaming it twice.
        playback.castingTo = { assetId -> cast.castingTo?.takeIf { cast.castingAsset == assetId } }
    }

    /**
     * Says that [item] is playing on a receiver instead of starting it here, with a way to
     * move it: "Play here" stops the receiver's media first, then calls [playHere].
     */
    fun castHolds(item: Route.Player, playHere: () -> Unit) {
        val device = playback.castingTo(item.assetId) ?: return
        toast(
            Toast.Kind.INFO,
            "Playing on $device",
            "Stop casting to watch it here.",
            action = ToastAction("Play here") {
                launch {
                    io { cast.control("stop") }.fold(
                        onSuccess = { playHere() },
                        onFailure = { toast(Toast.Kind.ERROR, "Couldn't stop casting", it.message) },
                    )
                }
            },
        )
    }

    internal val bridge = one.rarebit.heyarr.desktop.cast.BridgeClient({ config.bridgeUrl }, { config.bridgeKey })

    fun mediaUrl(url: String): String = mediaProxy.value.urlFor(url)

    /** What mpv plays for [target]: its HLS presentation when the node has one, else as planned, via the proxy. */
    fun mediaTarget(target: PlaybackTarget): PlaybackTarget =
        LocalPresentation.choose(target, ::mediaUrl, LocalPresentation::probe)

    fun closeMediaProxy() {
        cast.close()
        if (mediaProxy.isInitialized()) mediaProxy.value.close()
    }

    val artwork: ArtworkLoader = artworkLoader ?: ArtworkLoader({ config.baseUrl }, { credential })
    val external: ExternalMetadata =
        externalMetadata ?: DesktopExternalMetadata.create(enabled = { config.externalMetadata }, movieLookup = { key ->
            val result = checkNotNull(api) { "No node configured for movie metadata" }.discover(key.title)
            val hits = when (result) {
                is McpResult.Ok -> result.value
                is McpResult.Refused -> error(result.message)
            }
            one.rarebit.heyarr.desktop.state.MovieArtwork.select(key, hits)
        })
    val recent = RecentSearches(RecentSearches.defaultFile())

    var connection: Connection by mutableStateOf(
        if (config.baseUrl.isBlank()) Connection.UNCONFIGURED else Connection.UNKNOWN,
    )
        private set
    var lastLatencyMs: Long? by mutableStateOf(null)
        private set
    var lastOkAt: Long? by mutableStateOf(null)
        private set
    var lastFailure: String? by mutableStateOf(null)
        private set
    var probes: Int by mutableStateOf(0)
        private set
    var failures: Int by mutableStateOf(0)
        private set

    var index: LibraryIndex by mutableStateOf(LibraryIndex.EMPTY)
        private set
    var indexLoading: Boolean by mutableStateOf(false)
        private set

    /** Whether [index] holds a real answer from the node, rather than the empty stand-in before the first load. */
    var indexLoaded: Boolean by mutableStateOf(false)
        private set

    var profiles: List<QualityProfile> by mutableStateOf(emptyList())
        private set

    val toasts = mutableStateListOf<Toast>()
    private var toastSeq = 0L
    private var heartbeat: Job? = null

    // ── config ───────────────────────────────────────────────────────────────────

    /** Bumped when the node (URL or token) changes; screens that cache a node's answers reload on it. */
    var generation: Int by mutableStateOf(0)
        private set

    fun catalogChanged() {
        generation++
        refreshIndex()
    }

    fun save(updated: DesktopConfig) {
        settings.save(updated)
        if (updated.bridgeUrl != config.bridgeUrl || updated.bridgeKey != config.bridgeKey) bridge.clear()
        val otherNode = updated.baseUrl != config.baseUrl || updated.bearerToken != config.bearerToken
        config = updated
        artwork.reset()
        connection = if (updated.baseUrl.isBlank()) Connection.UNCONFIGURED else Connection.UNKNOWN
        if (otherNode) {
            cast.invalidate()
            profiles = emptyList()
            index = LibraryIndex.EMPTY
            indexLoaded = false
            generation++
        }
        refreshIndex()
        startHeartbeat()
    }

    // ── which copy of a film plays here (heyarr-kmp#225) ─────────────────────────

    /** Settings → Playback: which copy of a film this machine prefers. Machine-local. */
    val playbackPreference: QualityPreference get() = QualityPreference.of(config.playbackPreference)

    fun updatePlaybackPreference(next: QualityPreference) = keepLocally(config.copy(playbackPreference = next.key))

    /** The copy picked for [workId] on this machine, if any. */
    fun chosenCopy(workId: String): String? = config.chosenCopies[workId]

    /** Remember [assetId] as [workId]'s copy on this machine (the Version menu, the detail list). */
    fun chooseCopy(workId: String, assetId: String) {
        if (config.chosenCopies[workId] != assetId) {
            keepLocally(config.copy(chosenCopies = config.chosenCopies + (workId to assetId)))
        }
    }

    /**
     * A film's copies as this machine sees them: `:core`'s [Copies] over the screen, the
     * preference and the copy picked here. Null for a work with no video copies.
     */
    fun copiesFor(workId: String, assets: List<Track>, defaultId: String?): CopyChoice<Track>? =
        Copies.choose(assets, DesktopDisplay.fit, playbackPreference, chosenCopy(workId), defaultId)

    // A preference is not a node change: persist it without [save]'s reconnect and reloads.
    private fun keepLocally(updated: DesktopConfig) {
        settings.save(updated)
        config = updated
    }

    /**
     * The presented credential changed out-of-band (a device enrolment just completed, or
     * was forgotten) — the client was a guest and is now enrolled, or vice-versa. Rebuild
     * the session as [save] does for a node change: drop the owner-only caches, bump the
     * generation so screens reload, and re-probe. The credential itself is recomputed
     * live by [credential]; this only refreshes what depends on being enrolled.
     */
    fun reauthenticated() {
        cast.invalidate()
        profiles = emptyList()
        index = LibraryIndex.EMPTY
        indexLoaded = false
        generation++
        // Artwork fetched with the old credential may have been refused; let cards retry.
        artwork.reset()
        connection = if (config.baseUrl.isBlank()) Connection.UNCONFIGURED else Connection.UNKNOWN
        refreshIndex()
        startHeartbeat()
    }

    /** The name this desktop presents at enrolment (`POST /enrol` `name`) — hostname, else the OS user. */
    private fun defaultDeviceName(): String {
        val host = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() }
        val user = System.getProperty("user.name")?.takeIf { it.isNotBlank() }
        return host ?: user?.let { "$it's desktop" } ?: "heyarr desktop"
    }

    // ── connectivity ─────────────────────────────────────────────────────────────

    fun startHeartbeat() {
        heartbeat?.cancel()
        heartbeat = scope.launch {
            while (isActive) {
                probe()
                delay(if (connection == Connection.ONLINE) 30_000 else 8_000)
            }
        }
    }

    /**
     * One liveness probe. A transport failure is answered by dropping the transport's
     * connection pool and dialling once more before the node is called unreachable:
     * after the machine changes network the pool holds connections to a network that
     * is gone, and only a fresh dial can tell whether the node itself answers. Each
     * attempt is bounded, so a dead pool costs seconds, not the request timeout.
     */
    suspend fun probe() {
        // Read the credential ONCE, build the probe's client from it, and classify the answer
        // in ITS mode: a token saved or removed while a retry probe was in flight must not
        // blame (or spare) the wrong credential (heyarr-kmp#188).
        val sent = credential
        val a = apiFor(sent)
        if (a == null) {
            connection = Connection.UNCONFIGURED
            return
        }
        val t0 = nanoClock()
        var status = attempt(a)
        if (status == 0) {
            transport.reset()
            status = attempt(a)
        }
        probes++
        lastLatencyMs = (nanoClock() - t0) / 1_000_000
        connection = Connection.fromProbe(status, sent.mode())
        when (status) {
            200 -> {
                lastOkAt = System.currentTimeMillis()
                lastFailure = null
            }

            0 -> failures++

            else -> {
                failures++
                lastFailure = "HTTP $status from the node"
            }
        }
    }

    // A cancelled probe (the heartbeat restarting on a new configuration) is not a failure
    // and must not leave its message behind for the probe that replaced it: cancellation
    // propagates, everything else is the transport's answer.
    private suspend fun attempt(a: HeyarrApi): Int = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
        try {
            runInterruptible(Dispatchers.IO) { a.ping() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastFailure = e.message ?: e.javaClass.simpleName
            0
        }
    } ?: run {
        lastFailure = "no answer within ${PROBE_TIMEOUT_MS / 1000} s"
        0
    }

    /**
     * Called by any screen whose call died on the transport — flips the banner
     * immediately. A failure with no HTTP status is the transport itself, so its
     * pool is dropped too: the next call, and the next heartbeat, dial fresh.
     */
    fun noteTransportFailure(e: McpTransportException) {
        failures++
        lastFailure = e.message
        if (e.status == null) transport.reset()
        val refused = e.status == 401 || e.status == 403
        // A guest's refused call may have been an enrolled-only read (expected, see [io]); only
        // the heartbeat's guest-allowed probe can tell a node that declines this network as a
        // guest network, so leave the banner to it rather than blame a token never sent.
        if (refused && isGuest) return
        connection = if (refused) Connection.UNAUTHORIZED else Connection.OFFLINE
    }

    fun noteSuccess() {
        lastOkAt = System.currentTimeMillis()
        if (connection != Connection.ONLINE) connection = Connection.ONLINE
    }

    // ── library index + profiles ─────────────────────────────────────────────────

    fun refreshIndex() {
        // The want index (In library / Wanted / Missing) is owner state a guest cannot read;
        // asking for it would only earn a 403. Guests browse without it.
        if (isGuest) {
            index = LibraryIndex.EMPTY
            indexLoaded = false
            profiles = emptyList()
            return
        }
        val a = api ?: run {
            index = LibraryIndex.EMPTY
            indexLoaded = false
            return
        }
        scope.launch {
            indexLoading = true
            val result = io { a.desired() }
            indexLoading = false
            result.onSuccess {
                index = LibraryIndex(it)
                indexLoaded = true
            }
        }
        if (profiles.isEmpty()) scope.launch { io { a.qualityProfiles() }.onSuccess { profiles = it } }
    }

    /** Optimistic want: the row flips to Wanted at once and rolls back with the refusal on failure. */
    fun want(
        workId: String,
        title: String,
        profile: String,
        monitor: Boolean = true,
        reason: String? = null,
        onDone: (McpResult<*>?) -> Unit = {},
    ) {
        // Wanting is an enrolled surface; the UI routes a guest to "Sign in to save" first,
        // but guard here too so a stray call never fires an unauthenticated write at the node.
        if (isGuest) {
            onDone(null)
            return
        }
        val a = api ?: return
        val before = index
        index = index.withPendingWant(workId, profiles.firstOrNull { it.name == profile }?.id)
        scope.launch {
            val result = io { a.wantWork(workId, profile, monitor, reason) }
            result.onFailure {
                index = before
                onDone(null)
            }
            result.onSuccess { r ->
                when (r) {
                    is McpResult.Ok -> {
                        toast(Toast.Kind.SUCCESS, "Wanted “$title”", "Measured against the $profile profile.")
                        refreshIndex()
                    }

                    is McpResult.Refused -> {
                        index = before
                        refused(r)
                    }
                }
                onDone(r)
            }
        }
    }

    /**
     * The consumer "Get it": a monitored want at the profile the Want sheet would pre-select,
     * without the sheet. By id for a work the library knows, by title for a discovery hit.
     * Returns false and does nothing when no profile fits the kind (a book on a video-only
     * node), so the caller can open the sheet and let the person choose; [onManage] is the
     * toast's way into Manage to follow it.
     */
    fun getIt(workId: String?, title: String, type: MediaType, year: Int? = null, onManage: () -> Unit): Boolean {
        val profile = QualityProfiles.defaultFor(type, profiles)?.takeUnless { isGuest } ?: return false
        val a = api
        val key = titleKey(title, year, type)
        if (a != null && (workId != null || key !in requestedTitles)) {
            if (workId != null) {
                index = index.withPendingWant(workId, profiles.firstOrNull { it.name == profile }?.id)
            } else {
                requestedTitles[key] = false
            }
            scope.launch { sendGetIt(a, GetItRequest(workId, title, type, year, profile), onManage) }
        }
        return true
    }

    /**
     * Titles asked for by "Get it" this session: false while the request is in flight, true once
     * the node took it. A discovery hit has no work id the want index could report, so this is
     * what keeps its button from sending the same want twice.
     */
    val requestedTitles = mutableStateMapOf<String, Boolean>()

    /**
     * Keyed by session generation too: after the node or credential changes, an earlier request
     * (or a late answer to one) no longer matches anything the new identity shows.
     */
    fun titleKey(title: String, year: Int?, type: MediaType): String =
        "$generation|${type.name}|${title.trim().lowercase()}|${year ?: ""}"

    /**
     * A catalogued work's availability with no file information to hand, once this client's want
     * index has answered. A guest has no want index by design, and before it loads every work
     * reads as untracked — which [Availability.ofCatalogued] would take for "scanned, so held" —
     * so both stay neutral (null) rather than claim a file.
     */
    fun cataloguedAvailability(workId: String): Availability? =
        if (!isGuest && indexLoaded) Availability.ofCatalogued(index.statusOf(workId)) else null

    /** One "Get it": the work (by id, or by title for a discovery hit) and the profile it is wanted at. */
    private class GetItRequest(
        val workId: String?,
        val title: String,
        val type: MediaType,
        val year: Int?,
        val profile: String,
    )

    private suspend fun sendGetIt(a: HeyarrApi, req: GetItRequest, onManage: () -> Unit) {
        val (workId, title) = req.workId to req.title
        val key = titleKey(title, req.year, req.type)
        val result = io {
            if (workId != null) a.wantWork(workId, req.profile) else a.wantTitle(title, req.type, req.profile, req.year)
        }
        val ok = result.getOrNull() is McpResult.Ok
        when (val r = result.getOrNull()) {
            is McpResult.Ok -> toast(
                Toast.Kind.SUCCESS,
                "On its way: “$title”",
                "heyarr is looking for a copy.",
                action = ToastAction("Manage") { onManage() },
            )

            is McpResult.Refused -> refused(r)

            null -> Unit
        }
        if (workId == null) {
            if (ok) requestedTitles[key] = true else requestedTitles.remove(key)
        } else if (!ok) {
            // Withdraw this request's optimistic want now: the reload below can fail the same way.
            index = index.withoutPendingWant(workId)
        }
        // Reload rather than restore a snapshot: another want may have landed meanwhile, and the
        // node's answer is the only truth about this one.
        refreshIndex()
    }

    // ── errors → toasts ──────────────────────────────────────────────────────────

    /** Run [block] on IO, turning a transport failure into the offline banner + an error toast. */
    suspend fun <T> io(block: () -> T): Result<T> = withContext(Dispatchers.IO) { runCatching(block) }.also { r ->
        r.onSuccess { noteSuccess() }
        r.onFailure { e ->
            when {
                // A guest reaching an enrolled-only endpoint gets a 403 — that is expected, not
                // a broken connection. Swallow it quietly: browse/play still work, so the node
                // stays "online" and the caller just sees an empty result. The UI hides those
                // surfaces for guests anyway; this guards the ones that slip through.
                isGuest && e is McpTransportException && (e.status == 401 || e.status == 403) -> {}

                e is McpTransportException -> {
                    noteTransportFailure(e)
                    toast(Toast.Kind.ERROR, "Can't reach heyarr", e.message)
                }

                e is McpRefusedException -> toast(Toast.Kind.REFUSED, "heyarr refused", e.error.message, e.error.tool)

                else -> toast(Toast.Kind.ERROR, "Something went wrong", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun refused(r: McpResult.Refused) = toast(Toast.Kind.REFUSED, "Refused by ${r.tool}", r.message, r.tool)

    /**
     * A cast refusal, with an escape hatch. The client CANNOT reliably tell WHY a cast was
     * refused: the MCP layer masks a tool's reason as a generic "the tool failed" (it does not
     * leak internal detail), and the REST fallback can report a downstream error ("no renderer
     * answered") rather than the plan's codec verdict. So offer "Cast anyway" on any cast
     * refusal — [retry] re-casts with force_direct, which bypasses the codec plan-gate for a
     * device that decodes more than it declares (a TV that under-declares DD+ over DLNA). If the
     * device is genuinely off or truly cannot decode, the forced attempt simply refuses again —
     * no loop, since the retry path shows the plain refusal.
     */
    fun castRefused(r: McpResult.Refused, deviceName: String, retry: () -> Unit) {
        toast(
            Toast.Kind.REFUSED,
            "Couldn't cast to $deviceName",
            r.message,
            r.tool,
            action = ToastAction("Cast anyway") { retry() },
        )
    }

    fun refused(r: CastResult.Refused) = toast(Toast.Kind.REFUSED, "Refused by ${r.tool}", r.message, r.tool)

    fun castRefused(r: CastResult.Refused, deviceName: String, retry: () -> Unit) {
        toast(
            Toast.Kind.REFUSED,
            "Couldn't cast to $deviceName",
            r.message,
            r.tool,
            action = ToastAction("Cast anyway") { retry() },
        )
    }

    fun toast(
        kind: Toast.Kind,
        title: String,
        detail: String? = null,
        tool: String? = null,
        action: ToastAction? = null,
    ) {
        val t = Toast(++toastSeq, kind, title, detail, tool, action)
        toasts.add(t)
        scope.launch {
            delay(if (kind == Toast.Kind.REFUSED || kind == Toast.Kind.ERROR) 9_000 else 4_500)
            toasts.remove(t)
        }
    }

    fun dismiss(toast: Toast) {
        toasts.remove(toast)
    }

    /**
     * Launch [block] on the session's own scope, so it outlives the screen or menu that
     * started it. A cast fired from a picker that closes on click must NOT be cancelled
     * when that picker leaves composition — a screen-local rememberCoroutineScope would
     * cancel it (and its toast) mid-flight, which is exactly the "nothing happened" bug.
     */
    fun launch(block: suspend CoroutineScope.() -> Unit) = scope.launch(block = block)
}

private class DesktopDiscoveryBackend(private val api: HeyarrApi) : DiscoveryBackend {
    override fun providers() = api.providers()

    override fun discover(query: String): DiscoveryAnswer = when (val result = api.discover(query)) {
        is McpResult.Ok -> DiscoveryAnswer.Hits(result.value)
        is McpResult.Refused -> DiscoveryAnswer.Refused(McpError(result.code, result.message, result.tool))
    }
}

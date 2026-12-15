package one.rarebit.heyarr.desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.rarebit.heyarr.core.mcp.PlaybackStatus
import one.rarebit.heyarr.core.mcp.Renderer
import one.rarebit.heyarr.core.mcp.RendererListResult
import one.rarebit.heyarr.core.playback.clockLabel
import one.rarebit.heyarr.core.state.Toast
import one.rarebit.heyarr.desktop.cast.CastDevice
import one.rarebit.heyarr.desktop.cast.CastRecovery
import one.rarebit.heyarr.desktop.cast.CastStatus
import one.rarebit.heyarr.desktop.heyarr.McpResult
import one.rarebit.heyarr.desktop.state.AppSession
import one.rarebit.heyarr.ui.components.EmptyState
import one.rarebit.heyarr.ui.components.ErrorState
import one.rarebit.heyarr.ui.components.FilterChip
import one.rarebit.heyarr.ui.components.GhostButton
import one.rarebit.heyarr.ui.components.HeyarrIcons
import one.rarebit.heyarr.ui.components.IconButtonRound
import one.rarebit.heyarr.ui.components.KeyValue
import one.rarebit.heyarr.ui.components.Notice
import one.rarebit.heyarr.ui.components.Panel
import one.rarebit.heyarr.ui.components.SectionHeader
import one.rarebit.heyarr.ui.components.Skeleton
import one.rarebit.heyarr.ui.components.focusRing
import one.rarebit.heyarr.ui.theme.LocalMediaTheme
import one.rarebit.heyarr.ui.theme.Tokens

class NowPlayingState {
    /** The session generation this state was loaded for. */
    var generation = -1
    var rendererList by mutableStateOf<RendererListResult?>(null)
    var error by mutableStateOf<String?>(null)
    internal var selected by mutableStateOf<SelectedDevice?>(null)
    var bridgeSelected by mutableStateOf(false)
    var bridgeError by mutableStateOf<String?>(null)
    var status by mutableStateOf<McpResult<PlaybackStatus?>?>(null)
    var busy by mutableStateOf(false)
}

/**
 * Now playing / renderers — pick a device (`list_renderers`), watch its live
 * `playback_status` (polled every 2 s while the screen is open), and drive it with
 * `control_playback`. Everything shown here is what the device reports right now;
 * there is no history and no resume position, because heyarr cannot see either.
 */
@Composable
fun NowPlayingScreen(session: AppSession, state: NowPlayingState, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    fun load(refresh: Boolean = false) {
        val a = session.api ?: return
        state.error = null
        scope.launch {
            session.io {
                a.renderers(refresh).also {
                    runCatching { session.cast.discover() }
                    runCatching { session.bridge.discover() }
                }
            }.fold(
                onSuccess = { list ->
                    state.rendererList = list
                    if (state.selected == null) {
                        state.selected =
                            SelectedDevice.initial(session.cast.selected, list.renderers, session.cast.devices)
                    }
                },
                onFailure = { state.error = it.message },
            )
        }
    }
    // Loaded once per node: a new URL or token (session.generation) throws the cached answer away.
    LaunchedEffect(session.generation) {
        if (state.rendererList == null || state.generation != session.generation) {
            state.generation = session.generation
            load()
        }
    }
    ObserveSelectedStatus(session, state)
    fun control(action: String) = controlRenderer(session, state, action, scope)

    Column(
        modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        SectionHeader("Cast / renderer", subtitle = "Live playback reported by each renderer", trailing = {
            GhostButton("Search the network again", { load(refresh = true) }, icon = HeyarrIcons.Refresh)
        })
        when {
            state.error != null && state.rendererList == null -> ErrorState("Couldn't list renderers", state.error, {
                load()
            })

            state.rendererList == null -> Skeleton(Modifier.fillMaxWidth().height(40.dp))

            state.rendererList!!.renderers.isEmpty() && session.cast.devices.isEmpty() &&
                session.bridge.devices.isEmpty() -> EmptyState(
                "No renderers found",
                detail = "A device that is switched off is not listed — that is not the same as it not existing. " +
                    "Switch it on and search again.",
                icon = HeyarrIcons.Cast,
            )

            else -> DeviceTabs(session, state)
        }
        if (state.bridgeSelected) {
            BridgePanel(session, state, scope)
        } else {
            when (val selected = state.selected) {
                is SelectedDevice.Dlna -> RendererPanel(selected.renderer, state, ::control)
                is SelectedDevice.Cast -> CastPanel(session, state, selected.device, scope)
                null -> Unit
            }
        }
        Notice(
            "Playback position and history are the device's own report, live. heyarr keeps no play history this client can read.",
            icon = HeyarrIcons.Cast,
            tone = Tokens.slate,
        )
    }
}

@Suppress("FunctionNaming") // Compose components use title case.
@Composable
private fun ObserveSelectedStatus(session: AppSession, state: NowPlayingState) {
    LaunchedEffect(session.cast.selected?.id) {
        state.selected = state.selected.following(session.cast.selected)
    }
    // The two paths stay separate effects, each keyed on its own half of the selection, so
    // switching between a renderer and a receiver cancels one poll and starts the other.
    LaunchedEffect(state.selected.dlnaRenderer?.udn, session.config) {
        val renderer = state.selected.dlnaRenderer ?: return@LaunchedEffect
        val api = session.api ?: return@LaunchedEffect
        while (isActive) {
            session.io { api.playbackStatus(renderer.name) }.onSuccess { state.status = it }
            delay(2000)
        }
    }
    LaunchedEffect(state.selected.castReceiver?.id, session.generation) {
        val device = state.selected.castReceiver ?: return@LaunchedEffect
        val attached = session.io { session.cast.attach(device) }
        if (attached.isFailure) {
            session.toast(
                Toast.Kind.REFUSED,
                "Couldn't switch Cast controls",
                attached.exceptionOrNull()?.message ?: "Attach failed",
            )
            state.selected = state.selected.following(session.cast.selected)
            return@LaunchedEffect
        }
        while (isActive) {
            session.io { session.cast.refresh() }
            delay(2000)
        }
    }
}

@Suppress("FunctionNaming") // Compose components use title case.
@Composable
private fun DeviceTabs(session: AppSession, state: NowPlayingState) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (session.config.bridgeUrl.isNotBlank() && session.config.bridgeKey.isNotBlank()) {
            DeviceTab("Travel bridge", state.bridgeSelected) {
                state.bridgeSelected = true
                state.selected = null
            }
        }
        for (device in session.cast.devices) {
            DeviceTab(device.name, !state.bridgeSelected && state.selected.castReceiver?.id == device.id) {
                state.bridgeSelected = false
                state.selected = SelectedDevice.Cast(device)
            }
        }
        for (renderer in state.rendererList?.renderers.orEmpty()) {
            DeviceTab(renderer.name, !state.bridgeSelected && state.selected.dlnaRenderer?.udn == renderer.udn) {
                state.bridgeSelected = false
                state.selected = SelectedDevice.Dlna(renderer)
                state.status = null
            }
        }
    }
}

@Suppress("FunctionNaming", "MagicNumber") // Compose component and polling interval.
@Composable
private fun BridgePanel(session: AppSession, state: NowPlayingState, scope: CoroutineScope) {
    LaunchedEffect(state.bridgeSelected, session.config.bridgeUrl) {
        while (state.bridgeSelected && isActive) {
            session.io { session.bridge.refresh() }.fold(
                onSuccess = { state.bridgeError = null },
                onFailure = { state.bridgeError = it.message ?: "Bridge status unavailable" },
            )
            delay(3000)
        }
    }
    Panel(session.bridge.selected?.name ?: "Travel bridge") {
        state.bridgeError?.let { Notice(it, tone = Tokens.danger) }
        val st = session.bridge.status
        if (st == null || st.state == "idle") {
            Text("No bridge playback reported.", color = Tokens.textMuted)
        } else {
            val display = PlaybackStatus(
                renderer = session.bridge.selected?.name ?: "Bridge",
                state = st.state,
                playing = st.state == "PLAYING",
                elapsedSeconds = st.position.toLong(),
                durationSeconds = st.duration.toLong().takeIf { it > 0 },
                title = null,
            )
            fun act(action: String, seconds: Double? = null) {
                scope.launch {
                    state.busy = true
                    session.io { session.bridge.control(action, seconds) }.onFailure {
                        state.bridgeError = it.message ?: "Bridge control failed"
                    }
                    state.busy = false
                }
            }
            Transport(display, state.busy) { act(it) }
            if (st.canSeek && st.duration > 0) {
                var position by remember { mutableStateOf(0f) }
                var dragging by remember { mutableStateOf(false) }
                Slider(
                    value = (if (dragging) position else st.position.toFloat()).coerceIn(0f, st.duration.toFloat()),
                    onValueChange = {
                        dragging = true
                        position = it
                    },
                    onValueChangeFinished = {
                        act("seek", position.toDouble())
                        dragging = false
                    },
                )
            }
        }
    }
}

@Suppress("FunctionNaming") // Compose components use title case.
@Composable
private fun CastPanel(session: AppSession, state: NowPlayingState, device: CastDevice, scope: CoroutineScope) {
    val cast = session.cast
    Panel(device.name) {
        // While the manager seeks or relaunches the receiver, say so rather than leaving a spinner.
        cast.recovery?.takeIf { cast.selected?.id == device.id }?.let { r ->
            val (title, detail) = castRecoveryText(r)
            val tone = if (r.kind == CastRecovery.Kind.GAVE_UP) Tokens.danger else Tokens.warning
            Notice(title, tone = tone, icon = HeyarrIcons.Cast, detail = detail)
        }
        cast.error?.takeIf {
            cast.recovery?.kind != CastRecovery.Kind.GAVE_UP
        }?.let { Notice(it, tone = Tokens.danger) }
        val report = cast.status
        if (cast.selected?.id != device.id || report == null) {
            Text("No active media session reported.", color = Tokens.textMuted)
        } else if (report.error != null) {
            Text("Receiver playback failed: ${report.error}", color = Tokens.danger)
        } else {
            val display = PlaybackStatus(
                renderer = device.id,
                state = report.state,
                playing = report.state == "PLAYING",
                elapsedSeconds = report.position.toLong(),
                durationSeconds = report.duration?.toLong(),
                title = report.title,
            )
            fun act(action: String, seconds: Double? = null) {
                scope.launch {
                    state.busy = true
                    try {
                        session.io { cast.control(action, seconds) }
                    } finally {
                        state.busy = false
                    }
                }
            }
            Transport(display, state.busy) { act(it) }
            CastSubtitles(session, state, report, scope)
            val duration = report.duration
            if (duration != null && duration > 0) {
                var dragging by remember(device.id, report.mediaSessionId) { mutableStateOf(false) }
                var position by remember(device.id, report.mediaSessionId) { mutableStateOf(0f) }
                Slider(
                    value = (if (dragging) position else report.position.toFloat()).coerceIn(0f, duration.toFloat()),
                    onValueChange = {
                        dragging = true
                        position = it
                    },
                    onValueChangeFinished = {
                        act("seek", position.toDouble())
                        dragging = false
                    },
                    valueRange = 0f..duration.toFloat(),
                    enabled = !state.busy,
                )
            }
        }
    }
}

@Suppress("FunctionNaming") // Compose components use title case.
@Composable
private fun CastSubtitles(session: AppSession, state: NowPlayingState, report: CastStatus, scope: CoroutineScope) {
    if (!report.textTracks.isNullOrEmpty() && report.mediaSessionId != null) {
        fun select(id: Int?) {
            scope.launch {
                state.busy = true
                try {
                    session.io { session.cast.selectCaption(id, report.mediaSessionId) }.onFailure {
                        session.toast(Toast.Kind.REFUSED, "Couldn’t change subtitles", it.message.orEmpty())
                    }
                } finally {
                    state.busy = false
                }
            }
        }
        Text("Subtitles", style = MaterialTheme.typography.labelSmall)
        val active = report.activeTrackIds.orEmpty()
        FilterChip("Off", report.textTracks.none { it.id in active }, { select(null) }, enabled = !state.busy)
        for (track in report.textTracks) {
            FilterChip(track.name, track.id in active, { select(track.id) }, enabled = !state.busy)
        }
    }
}

/** The selected renderer: what it says it is doing, and the transport to drive it. */
@Composable
private fun RendererPanel(r: Renderer, state: NowPlayingState, control: (String) -> Unit) {
    Panel(r.name) {
        if (r.subtitle.isNotBlank()) {
            Text(
                r.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = Tokens.textMuted,
            )
        }
        when (val s = state.status) {
            null -> Skeleton(Modifier.fillMaxWidth().height(60.dp))

            is McpResult.Refused -> Notice("playback_status: ${s.message}", tone = Tokens.danger)

            is McpResult.Ok -> {
                val st = s.value
                if (st ==
                    null
                ) {
                    Text("No status reported.", color = Tokens.textMuted)
                } else {
                    Transport(st, state.busy, control)
                }
            }
        }
    }
}

/** Send a transport action to the selected renderer, then read its status back. */
private fun controlRenderer(session: AppSession, state: NowPlayingState, action: String, scope: CoroutineScope) {
    val r = state.selected.dlnaRenderer ?: return
    val a = session.api ?: return
    scope.launch {
        state.busy = true
        try {
            session.io {
                a.control(r.name, action)
            }.onSuccess { res -> if (res is McpResult.Refused) session.refused(res) }
            session.io { a.playbackStatus(r.name) }.onSuccess { state.status = it }
        } finally {
            state.busy = false
        }
    }
}

@Composable
private fun Transport(st: PlaybackStatus, busy: Boolean, control: (String) -> Unit) {
    val theme = LocalMediaTheme.current
    val playing = st.playing || st.state.equals("PLAYING", ignoreCase = true)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(10.dp).background(if (playing) theme.accent else Tokens.textDisabled, RectangleShape))
            Text(
                st.state.lowercase().replace('_', ' '),
                style = MaterialTheme.typography.titleMedium,
                color = Tokens.textPrimary,
            )
            st.title?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Tokens.textMuted) }
        }
        val dur = st.durationSeconds
        val frac = if (dur != null && dur > 0) (st.elapsedSeconds.toFloat() / dur).coerceIn(0f, 1f) else 0f
        Box(Modifier.fillMaxWidth().height(6.dp).background(Tokens.surface3, RectangleShape)) {
            Box(Modifier.fillMaxWidth(frac).height(6.dp).background(theme.accent, RectangleShape))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                clockLabel(st.elapsedSeconds) + (
                    dur?.let {
                        " / " + clockLabel(it)
                    } ?: ""
                    ),
                style = MaterialTheme.typography.labelMedium,
                color = Tokens.textMuted,
                modifier = Modifier.weight(1f),
            )
            if (playing) {
                IconButtonRound(HeyarrIcons.Pause, "Pause", {
                    control("pause")
                }, enabled = !busy, size = 44.dp, filled = true)
            } else {
                IconButtonRound(HeyarrIcons.Play, "Resume", {
                    control("resume")
                }, enabled = !busy, size = 44.dp, filled = true)
            }
            IconButtonRound(HeyarrIcons.Stop, "Stop", { control("stop") }, enabled = !busy, size = 44.dp)
        }
        if (st.elapsedSeconds == 0L &&
            playing
        ) {
            KeyValue(
                "position",
                "not reported — some devices report none until they have parsed enough of the stream",
                valueColor = Tokens.textMuted,
            )
        }
    }
}

/**
 * A renderer to pick, by the name the device gives itself. Unlike a filter chip it keeps that
 * name's own casing: "Speaker Two dB" must not become "SPEAKER TWO DB".
 */
@Composable
@Suppress("FunctionNaming") // Compose components follow the shared component naming convention.
private fun DeviceTab(name: String, selected: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier.focusRing(interaction, RoundedCornerShape(Tokens.radiusChip))
            .background(
                if (selected) Tokens.accent.copy(alpha = 0.12f) else Color.Transparent,
                RoundedCornerShape(Tokens.radiusChip),
            )
            .border(
                Tokens.hairline,
                if (selected) Tokens.accent else Tokens.border,
                RoundedCornerShape(Tokens.radiusChip),
            )
            .clickable(interactionSource = interaction, indication = null, role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            HeyarrIcons.Cast,
            contentDescription = null,
            tint = if (selected) Tokens.accent else Tokens.textMuted,
            modifier = Modifier.size(16.dp),
        )
        Text(
            name,
            style = MaterialTheme.typography.labelLarge.copy(letterSpacing = 0.sp),
            color = if (selected) Tokens.textPrimary else Tokens.textMuted,
        )
    }
}

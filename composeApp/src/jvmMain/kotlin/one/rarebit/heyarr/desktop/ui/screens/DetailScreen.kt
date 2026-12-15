package one.rarebit.heyarr.desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.rarebit.heyarr.core.auth.GuestGate
import one.rarebit.heyarr.core.auth.Surface
import one.rarebit.heyarr.core.feeds.FollowedItem
import one.rarebit.heyarr.core.heyarr.Candidate
import one.rarebit.heyarr.core.heyarr.DesiredItem
import one.rarebit.heyarr.core.heyarr.WantAcquisition
import one.rarebit.heyarr.core.library.Series
import one.rarebit.heyarr.core.mcp.ExternalId
import one.rarebit.heyarr.core.mcp.Renderer
import one.rarebit.heyarr.core.mcp.RendererListResult
import one.rarebit.heyarr.core.mcp.Replica
import one.rarebit.heyarr.core.mcp.Satisfaction
import one.rarebit.heyarr.core.state.ExternalEpisode
import one.rarebit.heyarr.core.state.ExternalMeta
import one.rarebit.heyarr.core.state.LibraryStatus
import one.rarebit.heyarr.core.state.MetaKey
import one.rarebit.heyarr.core.state.Toast
import one.rarebit.heyarr.core.theme.MediaType
import one.rarebit.heyarr.desktop.heyarr.McpResult
import one.rarebit.heyarr.desktop.library.PrimaryAsset
import one.rarebit.heyarr.desktop.library.Season
import one.rarebit.heyarr.desktop.library.Work
import one.rarebit.heyarr.desktop.library.WorkDetail
import one.rarebit.heyarr.desktop.music.Track
import one.rarebit.heyarr.desktop.state.AppSession
import one.rarebit.heyarr.desktop.ui.ContextPane
import one.rarebit.heyarr.desktop.ui.Route
import one.rarebit.heyarr.desktop.ui.components.Hero
import one.rarebit.heyarr.desktop.ui.components.HeroSkeleton
import one.rarebit.heyarr.desktop.ui.components.rememberCover
import one.rarebit.heyarr.ui.components.DashedDivider
import one.rarebit.heyarr.ui.components.ErrorState
import one.rarebit.heyarr.ui.components.FilterChip
import one.rarebit.heyarr.ui.components.GhostButton
import one.rarebit.heyarr.ui.components.HeyarrIcons
import one.rarebit.heyarr.ui.components.Notice
import one.rarebit.heyarr.ui.components.Panel
import one.rarebit.heyarr.ui.components.PrimaryButton
import one.rarebit.heyarr.ui.components.SecondaryButton
import one.rarebit.heyarr.ui.components.Skeleton
import one.rarebit.heyarr.ui.components.UnderlineTabs
import one.rarebit.heyarr.ui.components.focusRing
import one.rarebit.heyarr.ui.theme.HeyarrTextStyles
import one.rarebit.heyarr.ui.theme.LocalMediaTheme
import one.rarebit.heyarr.ui.theme.MediaScope
import one.rarebit.heyarr.ui.theme.MediaThemes
import one.rarebit.heyarr.ui.theme.Tokens

/** The Manage view's tabs: the tooling that keeps a work the way it should be. */
enum class DetailTab(val label: String) { RELEASES("Releases"), RULES("Rules"), HEALTH("Health") }

/** Everything the detail screen loads for one work, each piece independently. */
class DetailState(val workId: String) {
    var tab by mutableStateOf(DetailTab.RELEASES)

    /** The title page (false), or this work's Manage view: releases, rules and health. */
    var managing by mutableStateOf(false)
    var detail by mutableStateOf<WorkDetail?>(null)
    var detailError by mutableStateOf<String?>(null)
    var loading by mutableStateOf(true)
    var assets by mutableStateOf<List<Track>?>(null)
    var season by mutableStateOf<Int?>(null)
    var feedItems by mutableStateOf<List<FollowedItem>?>(null)
    var externalIds by mutableStateOf<List<ExternalId>>(emptyList())
    var satisfaction by mutableStateOf<Map<String, McpResult<Satisfaction?>>>(emptyMap())
    var candidates by mutableStateOf<Map<String, List<Candidate>>>(emptyMap())

    /** Each want's two-site status (heyarr-core ADR-0119), by want id; absent until it loads. */
    var acquisition by mutableStateOf<Map<String, WantAcquisition>>(emptyMap())
    var acquisitionError by mutableStateOf<String?>(null)
    var acquisitionRefused by mutableStateOf(false)
    var replicas by mutableStateOf<McpResult<List<Replica>>?>(null)
    var rendererList by mutableStateOf<RendererListResult?>(null)

    /** The asset a "Play on…" picker is open for, if any. */
    var castAssetId by mutableStateOf<String?>(null)
    var busy by mutableStateOf<String?>(null)

    /** Set by the screen each composition: how to open the embedded player. */
    var openPlayer: (Route.Player) -> Unit = {}

    /** Set by the screen each composition: how to open the e-book reader. */
    var openReader: (Route.Reader) -> Unit = {}
    var openVariant: (Work) -> Unit = {}
    var wantMenu by mutableStateOf(false)

    /** What a public source said about this work (cover, synopsis, TVmaze id) — labelled as external wherever shown. */
    var external by mutableStateOf<ExternalMeta?>(null)
    var externalEpisodes by mutableStateOf<List<ExternalEpisode>>(emptyList())

    /** Works the scanner minted for the same title's download folders (heyarr-core#470), folded under this one. */
    var variants by mutableStateOf<List<Work>>(emptyList())
}

/**
 * The one adaptive detail template, built around the work identity. The **title page** is what
 * you came for: the art, a synopsis when there is one, and the thing itself — seasons and
 * episodes with their thumbnails for a series, tracks for an album, the file for a film, the
 * archive for a feed — with no want state, scores or rule codes on the way. **Manage** (the top
 * bar's button, or Ctrl+M) is the same work's curator view: releases, rules and health, with
 * why this release in the context column.
 */
@Composable
// Compose naming; a screen or hero takes its content and callbacks as parameters.
@Suppress("FunctionNaming", "LongParameterList")
fun DetailScreen(
    session: AppSession,
    route: Route.Detail,
    state: DetailState,
    catalogWorks: List<Work>?,
    onBack: () -> Unit,
    onOpen: (Route) -> Unit,
    onWant: (String, String, MediaType) -> Unit,
    onGetIt: (String, String, MediaType) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var confirmRemoval by remember(route.workId) { mutableStateOf(false) }
    RemoveWorkDialog(session, route, confirmRemoval, { confirmRemoval = it }, onBack)
    val wants: List<DesiredItem> = session.index.wantsFor(route.workId)
    val detail = state.detail
    val type = detail?.work?.kind?.let { MediaType.from(it) } ?: route.typeHint

    fun load() = loadDetail(session, state, route.workId, catalogWorks, scope)
    fun loadWants() = loadWantDetails(session, state, wants, scope)
    bindNavigation(state, route, onOpen)
    LaunchedEffect(route.workId) { load() }
    // Each visit opens where its route says: a title from a shelf, Manage from Downloads or Missing.
    LaunchedEffect(route) {
        state.managing = route.curate
        // A visit straight into Manage (from Downloads or Missing) starts on Releases, wherever this
        // work's Manage view was last left.
        if (route.curate) state.tab = DetailTab.RELEASES
    }
    LaunchedEffect(wants.map { it.id }) { loadWants() }
    LoadDetailExtras(session, state, route.workId, detail, type)

    val seasons =
        remember(state.assets) {
            if (Series.isSeries(type.apiName ?: type.name)) Series.seasons(state.assets.orEmpty()) else emptyList()
        }

    // Outside the lazy list: a lazy item is only composed while it is on screen.
    if (detail != null && state.managing && !session.isGuest) {
        ContextPane { DetailContext(session, wants, state, onWant, detail) }
    }

    MediaScope(type) {
        // One scroll position per view: switching to Manage starts at its header, not wherever the
        // (longer) title page had been scrolled to.
        val listState = remember(route.workId, state.managing) { LazyListState() }
        LazyColumn(
            modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(horizontal = 32.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            val model = DetailModel(session, route, state, type, wants, seasons)
            if (state.managing) {
                manageView(model, onBack, { confirmRemoval = true }, ::loadWants, ::load)
            } else {
                titlePage(model, onBack, onGetIt, ::load)
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

/** Set each composition: how the detail state opens the player, the reader and a folded variant. */
private fun bindNavigation(state: DetailState, route: Route.Detail, onOpen: (Route) -> Unit) {
    state.openPlayer = { r -> onOpen(r) }
    state.openReader = { r -> onOpen(r) }
    state.openVariant =
        { v ->
            onOpen(Route.Detail(v.id, MediaType.from(v.kind), v.title, from = route.titleHint ?: "Back", curate = true))
        }
}

/** The pieces that wait on the work itself: replica health for its bytes, and a feed's items. */
@Composable
private fun LoadDetailExtras(
    session: AppSession,
    state: DetailState,
    workId: String,
    detail: WorkDetail?,
    type: MediaType,
) {
    LaunchedEffect(detail?.primaryAsset?.blobHash) {
        val hash = detail?.primaryAsset?.blobHash ?: return@LaunchedEffect
        val a = session.api ?: return@LaunchedEffect
        session.io { a.replicas(hash) }.onSuccess { state.replicas = it }
    }
    LaunchedEffect(type, workId) {
        if (type != MediaType.FEED && type != MediaType.PODCAST) return@LaunchedEffect
        val a = session.api ?: return@LaunchedEffect
        val source =
            session.io { a.followed() }.getOrNull()?.firstOrNull { it.workId == workId } ?: return@LaunchedEffect
        session.io { a.followedItems(source.id) }.onSuccess { state.feedItems = it }
    }
}

/** Back, Remove (enrolled, once the work has loaded) and the Watch/Curate switch. */
@Composable
@Suppress("FunctionNaming") // Compose components follow the shared component naming convention.
internal fun DetailTopBar(back: String, onBack: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        GhostButton(back, onBack, icon = HeyarrIcons.Back)
        Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            trailing()
        }
    }
}

/**
 * "Remove this title?" — composed on every frame of the detail screen so an in-flight removal and
 * its error survive the dialog closing; [open] only decides whether it shows.
 */
@Composable
private fun RemoveWorkDialog(
    session: AppSession,
    route: Route.Detail,
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var removing by remember(route.workId) { mutableStateOf(false) }
    var removalError by remember(route.workId) { mutableStateOf<String?>(null) }
    if (open) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!removing) onOpenChange(false) },
            title = { Text("Remove “${route.titleHint ?: "this title"}”?") },
            text = {
                Column {
                    Text(
                        "Stops following this title and removes its catalogue entry and download requests. Files are not deleted immediately; unused managed data may be reclaimed later.",
                    )
                    removalError?.let { Text(it, color = Tokens.danger) }
                }
            },
            confirmButton = {
                one.rarebit.heyarr.ui.components.PrimaryButton(
                    if (removing) "Removing…" else "Remove",
                    enabled = !removing,
                    onClick = {
                        val api = session.api ?: return@PrimaryButton
                        removing = true
                        removalError = null
                        scope.launch {
                            session.io { api.removeWork(route.workId) }.fold(
                                onSuccess = {
                                    session.catalogChanged()
                                    onOpenChange(false)
                                    onBack()
                                },
                                onFailure = { removalError = it.message ?: "Removal failed" },
                            )
                            removing = false
                        }
                    },
                )
            },
            dismissButton = { GhostButton("Cancel", { onOpenChange(false) }, enabled = !removing) },
        )
    }
}

/** Load the work and everything the screen shows beside it, each piece independently. */
private fun loadDetail(
    session: AppSession,
    state: DetailState,
    workId: String,
    catalogWorks: List<Work>?,
    scope: CoroutineScope,
) {
    val a = session.api ?: return
    state.loading = true
    state.detailError = null
    state.variants = emptyList()
    scope.launch {
        session.io { a.work(workId) }.fold(
            onSuccess = { d ->
                state.detail = d
                state.detailError = if (d == null) "This work no longer exists." else null
            },
            onFailure = { state.detailError = it.message },
        )
        state.loading = false
        val d = state.detail ?: return@launch
        scope.launch {
            session.io { a.seriesVariantsOf(d.work, catalogWorks) }.onSuccess { state.variants = it }
        }
        // The node stores a film's poster and overview centrally (heyarr-core ADR-0122); when it
        // has them, every device reads the same answer and none repeats the public lookup.
        if (session.config.externalMetadata && !d.nodeDescribes(MediaType.from(d.work.kind))) {
            val t = MediaType.from(d.work.kind)
            val feedRef = if (t == MediaType.FEED ||
                t == MediaType.PODCAST
            ) {
                session.io { a.followed() }.getOrNull()?.firstOrNull {
                    it.workId ==
                        d.work.id
                }?.feedRef
            } else {
                null
            }
            val meta = session.external.lookup(
                MetaKey(t, d.work.title, d.work.year, d.work.artist ?: d.work.author, feedRef),
            )
            state.external = meta
            meta?.tvmazeId?.let { id -> state.externalEpisodes = session.external.episodes(id) }
        }
    }
    scope.launch { session.io { a.assets(workId) }.onSuccess { state.assets = it } }
    scope.launch { session.io { a.externalIds(workId) }.onSuccess { state.externalIds = it } }
}

/** Load each want's satisfaction and indexer candidates. */
private fun loadWantDetails(session: AppSession, state: DetailState, wants: List<DesiredItem>, scope: CoroutineScope) {
    val a = session.api ?: return
    for (w in wants) {
        if (w.id.startsWith("pending:")) continue
        scope.launch {
            session.io { a.satisfaction(w.id) }.onSuccess { r ->
                state.satisfaction =
                    state.satisfaction + (w.id to r)
            }
        }
        scope.launch {
            session.io { a.candidates(w.id) }.onSuccess { c ->
                state.candidates =
                    state.candidates + (w.id to (c?.candidates ?: emptyList()))
            }
        }
        scope.launch {
            session.io { a.acquisition(w.id) }.onSuccess { s ->
                if (s != null) state.acquisition = state.acquisition + (w.id to s)
            }
        }
    }
}

/**
 * The work's sections as a strip of tracked labels over a dashed rule: OVERVIEW, RELEASES,
 * RULES, HEALTH. The active one is mint with a marker under it; no boxes.
 */
@Composable
@Suppress("FunctionNaming") // Compose components follow the shared component naming convention.
internal fun TabStrip(current: DetailTab, onSelect: (DetailTab) -> Unit) {
    UnderlineTabs(DetailTab.entries.map { it.label }, current.ordinal, { onSelect(DetailTab.entries[it]) })
}

/** Open the embedded player on one asset of this work. */
internal fun playLocal(
    session: AppSession,
    state: DetailState,
    blobHash: String,
    label: String,
    scope: kotlinx.coroutines.CoroutineScope,
    assetId: String? = null,
    type: MediaType = MediaType.MOVIE,
    workTitle: String? = null,
) {
    val id =
        assetId ?: state.assets?.firstOrNull { it.blobHash == blobHash }?.id ?: state.detail?.primaryAsset?.assetId
            ?: blobHash
    val title = workTitle ?: state.detail?.work?.title ?: label
    val sub = label.takeIf { it != title }?.removePrefix("$title — ")
    state.openPlayer(Route.Player(state.workId, id, blobHash, title, sub, typeHint = type, from = "Back"))
}

internal fun toggleCast(
    session: AppSession,
    state: DetailState,
    assetId: String,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    state.castAssetId = if (state.castAssetId == assetId) null else assetId
    if (state.rendererList == null) {
        scope.launch {
            session.api?.let { api ->
                session.io {
                    api.renderers().also {
                        runCatching { session.cast.discover() }
                        runCatching { session.bridge.discover() }
                    }
                }
                    .onSuccess { state.rendererList = it }
            }
        }
    }
}

package one.rarebit.heyarr.desktop.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.rarebit.heyarr.core.auth.GuestGate
import one.rarebit.heyarr.core.auth.Surface
import one.rarebit.heyarr.core.heyarr.DesiredItem
import one.rarebit.heyarr.core.library.Series
import one.rarebit.heyarr.core.playback.CopyChoice
import one.rarebit.heyarr.core.state.Availability
import one.rarebit.heyarr.core.state.LibraryStatus
import one.rarebit.heyarr.core.state.Toast
import one.rarebit.heyarr.core.theme.MediaType
import one.rarebit.heyarr.desktop.library.Episode
import one.rarebit.heyarr.desktop.library.PrimaryAsset
import one.rarebit.heyarr.desktop.library.Season
import one.rarebit.heyarr.desktop.library.WorkDetail
import one.rarebit.heyarr.desktop.music.Track
import one.rarebit.heyarr.desktop.state.AppSession
import one.rarebit.heyarr.desktop.state.FilmCopies
import one.rarebit.heyarr.desktop.ui.Route
import one.rarebit.heyarr.desktop.ui.components.Artwork
import one.rarebit.heyarr.desktop.ui.components.Hero
import one.rarebit.heyarr.desktop.ui.components.HeroFacts
import one.rarebit.heyarr.desktop.ui.components.rememberCover
import one.rarebit.heyarr.ui.components.GetItButton
import one.rarebit.heyarr.ui.components.GhostButton
import one.rarebit.heyarr.ui.components.HeyarrIcons
import one.rarebit.heyarr.ui.components.Notice
import one.rarebit.heyarr.ui.components.Panel
import one.rarebit.heyarr.ui.components.PrimaryButton
import one.rarebit.heyarr.ui.components.SecondaryButton
import one.rarebit.heyarr.ui.components.SectionLabel
import one.rarebit.heyarr.ui.components.Skeleton
import one.rarebit.heyarr.ui.theme.CardAspect
import one.rarebit.heyarr.ui.theme.MediaThemes
import one.rarebit.heyarr.ui.theme.Tokens

/** The detail screen's header: the art, the facts that matter for this kind of work, and what to do next. */
@Composable
@Suppress("FunctionNaming") // Compose components follow the shared component naming convention.
internal fun DetailHero(m: DetailModel, detail: WorkDetail, onGetIt: (String, String, MediaType) -> Unit) {
    val session = m.session
    val type = m.type
    val state = m.state
    val seasons = m.seasons
    val scope = rememberCoroutineScope()
    // The hero is drawn wide only when the node has a backdrop to fill it; otherwise it
    // shows the poster in the poster shape the cards use, never a centre-cropped poster.
    val heroWide = detail.backdropPath != null && (type == MediaType.MOVIE || type == MediaType.SERIES)
    val cover by rememberCover(
        session,
        type,
        detail.work.title,
        detail.heroArtPath(type),
        detail.work.year,
        detail.work.artist ?: detail.work.author,
        preferLandscape = heroWide,
    )
    val art = cover.bitmap
    val status = session.index.statusOf(detail.work.id)
    val asset = detail.primaryAsset
    // A feed's archive is its own; anything else is ready once there is a file to play.
    val availability = when (type) {
        MediaType.FEED, MediaType.PODCAST -> Availability.ofCatalogued(status)
        else -> Availability.of(status, playable = asset != null || seasons.any { it.held > 0 })
    }
    val work = detail.work
    val first = Series.firstPlayable(seasons)
    val actions = HeroActions(session, state, detail, type, scope)
    val copies = if (type == MediaType.MOVIE) {
        session.copiesFor(state.workId, state.assets.orEmpty(), detail.primaryAsset?.assetId)
    } else {
        null
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        IdentityBlock(
            title = work.title,
            type = type,
            aspect = if (heroWide) CardAspect.WIDE else MediaThemes.of(type).aspect,
            meta = heroMeta(detail, type, seasons, state, copies),
            artwork = art,
            availability = availability,
            synopsis = { SynopsisBlock(detail, type, seasons, state) },
            actions = {
                HeroPrimaryAction(actions, first, availability) { onGetIt(work.id, work.title, type) }
                HeroSecondaryActions(actions, first)
            },
        )
        notHeldNote(availability)?.let { Notice(it, tone = Tokens.slate) }
        CastPicker(session, state)
    }
}

/**
 * A film's meta line: the year, then the picture and size of the copy that plays on this
 * machine (heyarr-kmp#225) — not merely the node's oldest — and how many copies are held.
 */
private fun movieMeta(detail: WorkDetail, state: DetailState, copies: CopyChoice<Track>?): List<String?> {
    val asset = detail.primaryAsset
    val file = copies?.picked?.asset ?: state.assets?.firstOrNull { it.blobHash == asset?.blobHash }
    return listOf(
        detail.work.year?.toString(),
        copies?.picked?.picture ?: file?.let { Series.qualityTags(it).joinToString(" · ").ifBlank { null } },
        (file?.sizeBytes ?: asset?.sizeBytes)?.let { PrimaryAsset.formatBytes(it) },
        copies?.copies?.size?.takeIf { it > 1 }?.let { "$it copies" },
    )
}

/** The hero's meta line: the facts that matter for this kind of work. */
private fun heroMeta(
    detail: WorkDetail,
    type: MediaType,
    seasons: List<Season>,
    state: DetailState,
    copies: CopyChoice<Track>?,
): List<String?> {
    val asset = detail.primaryAsset
    val work = detail.work
    val held = seasons.sumOf { it.held }
    return when (type) {
        MediaType.SERIES -> listOf(
            work.year?.toString(),
            if (seasons.isNotEmpty()) {
                "${seasons.count {
                    it.number != null && it.number != 0
                }} seasons"
            } else {
                null
            },
            if (state.assets !=
                null
            ) {
                "$held episodes"
            } else {
                null
            },
        )

        MediaType.MOVIE -> movieMeta(detail, state, copies)

        MediaType.BOOK -> listOf(work.author, work.year?.toString(), asset?.mime?.substringAfter('/')?.uppercase())

        MediaType.MUSIC -> listOf(
            work.artist,
            work.year?.toString(),
            "${state.assets.orEmpty().count {
                it.isAudio && it.isPlayable
            }} tracks",
        )

        else -> listOf(work.year?.toString(), work.kind)
    }
}

/** What the hero's buttons do, bound to one work on the detail screen and that screen's hero scope. */
private class HeroActions(
    val session: AppSession,
    val state: DetailState,
    val detail: WorkDetail,
    val type: MediaType,
    val scope: CoroutineScope,
) {
    fun play(blobHash: String, label: String, assetId: String?) {
        playLocal(session, state, blobHash, label, scope, assetId = assetId, type = type)
    }

    /**
     * Play the work from the start: the copy of it that suits this screen when the work
     * holds several (heyarr-kmp#225), else [asset], the node's `primary_asset` — merely the
     * oldest copy, which may be a 2160p remux this machine has re-encoded for it.
     */
    fun playWork(asset: PrimaryAsset) {
        val choice = if (type == MediaType.SERIES) {
            null
        } else {
            session.copiesFor(state.workId, state.assets.orEmpty(), asset.assetId)
        }
        if (choice != null) playCopy(choice) else play(asset.blobHash, detail.work.title, asset.assetId)
    }

    /**
     * Play [choice]'s picked copy, offering every copy to the player's Version menu; [chosen]
     * (the detail screen's list) remembers it as this work's copy on this machine.
     */
    fun playCopy(choice: CopyChoice<Track>, chosen: Boolean = false) {
        val copy = choice.picked
        val hash = copy.asset.blobHash ?: return
        if (chosen) session.chooseCopy(state.workId, copy.asset.id)
        session.playback.filmCopies = FilmCopies(state.workId, choice.copies)
        play(hash, detail.work.title, copy.asset.id)
    }

    fun openLocal() {
        val a = detail.primaryAsset ?: return
        scope.launch {
            state.busy = "open"
            val msg = session.io {
                session.openExternally.open(
                    session.config.baseUrl,
                    a.blobHash,
                    session.credential,
                    null,
                    a.mime,
                    detail.work.title,
                )
            }.getOrNull()
            state.busy = null
            if (msg != null) session.toast(Toast.Kind.INFO, msg)
        }
    }

    fun openBook() {
        val a = detail.primaryAsset ?: return
        val fn = state.assets?.firstOrNull { it.blobHash == a.blobHash }?.filename
        state.openReader(
            Route.Reader(
                state.workId,
                a.assetId ?: a.blobHash,
                a.blobHash,
                detail.work.title,
                a.mime,
                fn,
                from = "Back",
            ),
        )
    }
}

/** The hero's one primary call to action: play, look for a copy, want it — or nothing, for a guest. */
@Composable
@Suppress("FunctionNaming") // Compose components follow the shared component naming convention.
private fun HeroPrimaryAction(actions: HeroActions, first: Episode?, availability: Availability, onGetIt: () -> Unit) {
    val session = actions.session
    val state = actions.state
    val type = actions.type
    val work = actions.detail.work
    val asset = actions.detail.primaryAsset
    val theme = MediaThemes.of(type)
    val idle = state.busy == null
    when {
        type == MediaType.SERIES && first != null -> PrimaryButton(
            "Play ${first.code ?: ""}".trim(),
            { actions.play(first.asset.blobHash!!, Series.playTitle(work, first), first.asset.id) },
            icon = HeyarrIcons.Play,
            enabled = idle,
        )

        // Nothing held: get it, follow its progress in Manage, or (a guest) no primary CTA at all.
        asset == null -> NothingHeldAction(actions, availability, onGetIt)

        // A game's held asset is its installer: the Play block below installs and
        // launches it, and streaming or casting a setup .exe is never what Play means.
        type == MediaType.GAME -> Unit

        type == MediaType.BOOK -> PrimaryButton(
            theme.ctaLabel,
            actions::openBook,
            icon = HeyarrIcons.Read,
            enabled = idle,
        )

        type == MediaType.FEED -> PrimaryButton(
            theme.ctaLabel,
            actions::openLocal,
            icon = HeyarrIcons.OpenExternal,
            enabled = idle,
        )

        else -> PrimaryButton(
            theme.ctaLabel,
            { actions.playWork(asset) },
            icon = HeyarrIcons.Play,
            enabled = idle,
        )
    }
}

/** The primary CTA when this work holds no file: Get it, or — when heyarr is already on it — its progress in Manage. */
@Composable
@Suppress("FunctionNaming") // Compose components follow the shared component naming convention.
private fun NothingHeldAction(actions: HeroActions, availability: Availability, onGetIt: () -> Unit) {
    when {
        availability.offersGetIt(actions.session.mode) ->
            GetItButton(onGetIt, primary = true, title = actions.detail.work.title)

        availability == Availability.ON_ITS_WAY || availability == Availability.NOT_AVAILABLE ->
            SecondaryButton("See progress", { actions.state.managing = true }, icon = HeyarrIcons.Forward)

        // Guest, nothing to play and nothing to ask for: no primary CTA.
        else -> Unit
    }
}

/** A plain line under the hero for a work with nothing to play yet; null when it plays, or Get it says enough. */
private fun notHeldNote(availability: Availability): String? = when (availability) {
    Availability.ON_ITS_WAY -> "Nothing to play yet — heyarr is getting a copy."
    Availability.NOT_AVAILABLE -> "Nothing to play yet — no acceptable copy has turned up. See progress for why."
    else -> null
}

/** The hero's secondary action: cast it to a renderer. */
@Composable
@Suppress("FunctionNaming") // Compose components follow the shared component naming convention.
private fun HeroSecondaryActions(actions: HeroActions, first: Episode?) {
    val session = actions.session
    val type = actions.type
    val asset = actions.detail.primaryAsset
    val castId = if (type == MediaType.SERIES) (first?.asset?.id) else asset?.assetId
    // Books, articles and games are opened, read or installed — never cast.
    if (castId != null && type !in NOT_CAST) {
        SecondaryButton("Play on…", {
            toggleCast(session, actions.state, castId, actions.scope)
        }, icon = HeyarrIcons.Cast)
    }
}

private val NOT_CAST = setOf(MediaType.BOOK, MediaType.FEED, MediaType.GAME)

@Composable
private fun CastPicker(session: AppSession, state: DetailState) {
    val scope = rememberCoroutineScope()
    val assetId = state.castAssetId ?: return
    Panel("Play on a renderer", trailing = { GhostButton("Close", { state.castAssetId = null }) }) {
        val rl = state.rendererList
        when {
            rl == null -> Skeleton(Modifier.fillMaxWidth().height(36.dp))

            rl.renderers.isEmpty() && session.cast.devices.isEmpty() && session.bridge.devices.isEmpty() -> Text(
                "No renderers found. A device that is switched off will not be listed — that is not the same as it not existing.",
                style = MaterialTheme.typography.bodyMedium,
                color = Tokens.textMuted,
            )

            else -> RendererGroups(rl, session.cast.devices, onPick = { x ->
                val a = session.api ?: return@RendererGroups
                state.castAssetId = null
                Caster(session, a, x, before = { state.busy = "cast" }, after = { state.busy = null }).cast(assetId)
            }, onCast = { device ->
                state.castAssetId = null
                val episodes = Series.seasons(state.assets.orEmpty()).flatMap { it.episodes }
                castLocally(session, device, assetId, state.detail?.work?.title.orEmpty().ifBlank { "Media" }, episodes)
            }, bridgeDevices = session.bridge.devices, onBridge = { device ->
                state.castAssetId = null
                castViaBridge(session, device, assetId, state.detail?.work?.title.orEmpty().ifBlank { "Media" })
            })
        }
        GhostButton("Search the network again", {
            scope.launch {
                session.api?.let { a ->
                    session.io {
                        a.renderers(refresh = true).also {
                            runCatching { session.cast.discover() }
                            runCatching { session.bridge.discover() }
                        }
                    }
                        .onSuccess { state.rendererList = it }
                }
            }
        })
    }
}

/**
 * A work's identity, first: its art at the art's own shape (a poster stays a poster), then the
 * eyebrow, the title at display size, the facts, the synopsis and what to do next. On a narrow
 * window the art stacks above the text instead of squeezing it.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList") // Compose naming; one slot per part of the block.
private fun IdentityBlock(
    title: String,
    type: MediaType,
    aspect: CardAspect,
    meta: List<String?>,
    artwork: ImageBitmap?,
    availability: Availability?,
    synopsis: @Composable () -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    val artWidth = when (aspect) {
        CardAspect.WIDE -> 420.dp
        CardAspect.POSTER -> 240.dp
        CardAspect.SQUARE -> 280.dp
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < artWidth + IDENTITY_TEXT_MIN
        val art: @Composable () -> Unit = {
            Artwork(
                artwork,
                type,
                Modifier.width(artWidth).aspectRatio(aspect.ratio).clip(RoundedCornerShape(Tokens.radiusCard)),
                contentDescription = "Artwork for $title",
                seed = title,
                contentScale = ContentScale.Crop,
            )
        }
        val text: @Composable (Modifier) -> Unit = { m ->
            Column(m, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                SectionLabel(type.label)
                Text(
                    title,
                    style = MaterialTheme.typography.displayLarge,
                    color = Tokens.textPrimary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                HeroFacts(type, meta, availability)
                synopsis()
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    actions()
                }
            }
        }
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                art()
                text(Modifier.fillMaxWidth())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                art()
                text(Modifier.weight(1f))
            }
        }
    }
}

/** Below this width beside the art, the identity block stacks. */
private val IDENTITY_TEXT_MIN = 360.dp

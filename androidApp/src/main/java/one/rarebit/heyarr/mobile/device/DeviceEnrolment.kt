package one.rarebit.heyarr.mobile.device

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.rarebit.heyarr.mobile.login.LoginUiState
import one.rarebit.spaces.core.auth.Credential
import one.rarebit.spaces.core.net.HttpTransport
import one.rarebit.voidwhichbinds.DeviceIdentity
import one.rarebit.voidwhichbinds.Membership
import one.rarebit.voidwhichbinds.MembershipOp
import one.rarebit.voidwhichbinds.auth.DeviceCredential
import one.rarebit.voidwhichbinds.custody.android.DeviceKeyInfo
import one.rarebit.voidwhichbinds.custody.android.DeviceKeyring
import one.rarebit.voidwhichbinds.custody.android.PairInvite

/**
 * Device enrolment for the app's ViewModel: this phone's keys (voidbind-client
 * `DeviceKeyStore`), the Enrol screen's state as a projection of the app-scoped
 * [PairingCoordinator], the deep-link invite that waits for a key, adopting the `Device`
 * credential once the node accepts the admission, and the membership re-check a `401`
 * triggers. Split out of `AppViewModel` so the session/config/library half and this half
 * can be read (and changed) apart; `AppViewModel` keeps the public surface and delegates.
 *
 * What it changes on the session side (the credential, the login banner, reloading the
 * library) goes through [Host], in the same order the ViewModel did it inline.
 */
internal class DeviceEnrolment(
    private val scope: CoroutineScope,
    private val pairing: PairingCoordinator,
    /** The bare transport the public, unauthenticated membership read uses. */
    private val rawTransport: HttpTransport,
    private val host: Host,
    /** Where a refused or ignored custody action is noted (Logcat on the phone; nowhere in tests). */
    private val log: (String) -> Unit = {},
) {
    /**
     * How long the device keys have been unavailable, across app starts (the custody library's
     * bounded way out); persisted once [attachDevice] is given a store.
     */
    internal var custodyFailures = CustodyFailureLog(InMemoryCustodyFailureStore())
        @VisibleForTesting set

    /**
     * What a confirmed [resetCustody] runs instead of the keyring's own `resetCustody()`: null on
     * the phone. A seam so the allowed reset path is unit-tested without a Keystore.
     */
    @VisibleForTesting
    internal var resetKeys: (() -> Unit)? = null

    /** The session side of the ViewModel that enrolment reads and drives. */
    interface Host {
        /** The node the phone talks to right now. */
        val baseUrl: String

        /** The live `Device` credential (cert + proof in force), once adopted. */
        var deviceCredential: DeviceCredential?

        /** The credential the app presents; null browses as a guest. */
        var credential: Credential?

        fun setLoginState(state: LoginUiState)
        fun loadSessionAuthority()
        fun startGuestBrowsing()
        fun signOut()
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / MILLIS_PER_SECOND

    /** The phone's [DeviceKeyring], once the Activity attached it ([attachDevice]). */
    var keyring: DeviceKeyring? = null
        private set

    private val _enrolState = MutableStateFlow<EnrolUiState>(EnrolUiState.Loading)
    val enrolState: StateFlow<EnrolUiState> = _enrolState.asStateFlow()

    /** This phone's device keys (key, honest tier, cert), once read. */
    private val deviceInfo = MutableStateFlow<DeviceKeyInfo?>(null)

    /** True while [enrolState] is a projection of the coordinator's (non-idle) state. */
    private var showingPairing = false

    /** The admission op this ViewModel already adopted on its own (see reflectPairing). */
    private var autoAdoptedOp: String? = null

    init {
        // The Enrol screen's state is a projection of the app-scoped pairing wherever
        // one is in flight or just ended; the resting states (keys / no keys / adopted)
        // are this ViewModel's own.
        scope.launch { pairing.state.collect { reflectPairing(it) } }
    }

    /** What the Enrol screen shows when no pairing is in flight. */
    private fun restingState(info: DeviceKeyInfo? = deviceInfo.value): EnrolUiState = when {
        info == null -> EnrolUiState.Unprovisioned
        info.certToken != null -> EnrolUiState.Enrolled(info, "This device holds an admission.", needsAdmin = false)
        else -> EnrolUiState.Ready(info)
    }

    private suspend fun reflectPairing(ps: PairingState) {
        val info = deviceInfo.value
        when (ps) {
            PairingState.Idle -> if (showingPairing) {
                showingPairing = false
                _enrolState.value = restingState()
            }

            is PairingState.Joining -> {
                info ?: return
                showingPairing = true
                _enrolState.value = EnrolUiState.Joining(info, ps.inviteQr, ps.sameDevice, ps.deadlineMillis)
            }

            is PairingState.CompareSas -> {
                info ?: return
                showingPairing = true
                _enrolState.value =
                    EnrolUiState.CompareSas(
                        info,
                        ps.sas,
                        ps.sameDevice,
                        ps.deadlineMillis,
                        ps.awaitingAdmission,
                        ps.handedOff,
                    )
            }

            is PairingState.Registering -> {
                info ?: return
                showingPairing = true
                _enrolState.value = EnrolUiState.Registering(info)
            }

            is PairingState.Enrolled -> {
                showingPairing = true
                val ring = keyring
                val fresh = if (ring !=
                    null
                ) {
                    withContext(Dispatchers.IO) { runCatching { ring.info() }.getOrNull() }
                } else {
                    null
                }
                val shown = fresh ?: info ?: return
                deviceInfo.value = shown
                _enrolState.value =
                    EnrolUiState.Enrolled(shown, ps.registration, ps.needsAdmin, retriable = ps.retriable)
                // The node accepted the admission: sign in with it now, no "Continue" to tap.
                // Keyed on the op so a re-reported Enrolled (a recreation) adopts once.
                if (EnrolAdvance.adoptsOnEnrolled(ps.registered, ps.needsAdmin, ps.retriable) &&
                    autoAdoptedOp != ps.op
                ) {
                    autoAdoptedOp = ps.op
                    useDeviceCredential()
                }
            }

            is PairingState.Failed -> {
                showingPairing = true
                _enrolState.value = EnrolUiState.Error(info, ps.message, ps.kind)
            }
        }
    }

    /**
     * An invite that arrived by deep link from Cruciform on this phone
     * (`heyarr-mobile://pair?invite=…`, voidbind-kmp ADR-0006) while this phone could
     * not join it yet — no device key (the user must create one, which prompts for a
     * fingerprint) or the keys still being read. Joined automatically as soon as the
     * phone is [EnrolUiState.Ready]; shown on the Enrol screen meanwhile so the user
     * knows why they are being asked for a key. Cleared on join, forget, or a fresh link.
     */
    private val _parkedInvite = MutableStateFlow<String?>(null)
    val parkedInvite: StateFlow<String?> = _parkedInvite.asStateFlow()

    /**
     * Attach the phone's [DeviceKeyring] (needs an Activity for the biometric prompt).
     * Reads the device keys — provisioning them on first run, which shows the prompt —
     * and, if a cert is already stored, adopts the Device credential straight away so
     * an enrolled phone never falls back to the QR session.
     */
    fun attachDevice(ring: DeviceKeyring, failures: CustodyFailureStore? = null) {
        keyring = ring
        failures?.let { custodyFailures = CustodyFailureLog(it) }
        if (host.deviceCredential != null) return
        readDevice(ring)
    }

    /**
     * Read the device keys without provisioning and land in the matching resting state. A
     * `CustodyLostException` lands in [EnrolUiState.CustodyLost] or [EnrolUiState.CustodyUnavailable]
     * (never a reset), with the phone browsing as a guest; the failure counts toward the bounded
     * way out ([custodyFailures], once per app start). A read that works does not end that run:
     * only a signature does, since `peek()` never opens the signing key.
     */
    private fun readDevice(ring: DeviceKeyring) {
        scope.launch {
            // peek(): never provisions, so a fresh install does not open with a biometric prompt.
            val result = withContext(Dispatchers.IO) { runCatching { ring.peek() } }
            result.onSuccess { info ->
                deviceInfo.value = info
                when {
                    // Not enrolled → browse as a guest straight away (the default); the QR/
                    // device flow is the optional "Sign in to save" upgrade on top.
                    info == null -> {
                        _enrolState.value = EnrolUiState.Unprovisioned
                        host.startGuestBrowsing()
                    }

                    // A dismissed fingerprint prompt leaves it Locked and browsing as a guest,
                    // with "Unlock" one tap away, never a loop of prompts (heyarr-kmp#243).
                    info.certToken != null -> if (!adoptStored(info) { ring.identity() }) host.startGuestBrowsing()

                    else -> {
                        _enrolState.value = EnrolUiState.Ready(info)
                        // A pairing already in flight / just ended in the app-scoped holder
                        // (a recreation, or a restart reporting an interrupted one) wins.
                        if (pairing.state.value !is PairingState.Idle) reflectPairing(pairing.state.value)
                        continueParkedInvite()
                        host.startGuestBrowsing()
                    }
                }
            }.onFailure {
                // Custody that cannot be used, or any other key-store hiccup, still lets the phone
                // browse as a guest.
                _enrolState.value = custodyStateOr(it) { e ->
                    EnrolUiState.Error(null, "device key unavailable: ${e.message}")
                }
                host.startGuestBrowsing()
            }
        }
    }

    /**
     * The node changed (`AppViewModel.switchNode`, after it dropped the old node's session
     * authority, playback and login). A QR/web-login session token is only good at the node
     * that minted it, so it goes. This phone's admission does not: there is one per phone (in
     * [DeviceKeyring]) and heyarr-core verifies it at any node the user is pinned to.
     *
     *  - A live `Device` credential is kept as is — no re-mint, so no biometric prompt — and
     *    the new node's session authority is read with it.
     *  - Otherwise (a QR session, or nothing) the credential is dropped and the phone browses
     *    as a guest. The stored admission is NOT re-adopted here: with no live device
     *    credential the user either signed in by QR or explicitly signed out, and re-adopting
     *    would silently undo that "Sign out" (Codex review on #186). App start still adopts it
     *    ([attachDevice]), as it always has.
     *
     * Never [Host.signOut]: that is the user's explicit "Sign out" (heyarr-kmp#185).
     */
    fun onNodeChanged() {
        if (host.deviceCredential != null && host.credential is Credential.Device) {
            host.loadSessionAuthority()
            return
        }
        host.credential = null
        host.deviceCredential = null
        host.setLoginState(LoginUiState.Idle)
        host.startGuestBrowsing()
    }

    /**
     * An invite handed to us by Cruciform on this phone (the `heyarr-mobile://pair` deep
     * link). Already validated by [one.rarebit.heyarr.mobile.device.PairDeepLink] through
     * the library's parser; re-checked in [joinPairing] regardless. Joins straight away
     * when this phone has an unenrolled device key; otherwise **parks** it — a fresh
     * install first needs its key created (a fingerprint prompt the user must answer,
     * so it is never auto-triggered by a link), and a phone still reading its keys
     * continues when the read lands ([attachDevice]). An already-enrolled phone refuses:
     * it holds an admission, and only the user can choose to forget it.
     */
    fun receiveInviteLink(inviteQr: String) {
        val invite = when (val checked = PairInvite.check(inviteQr)) {
            is PairInvite.Valid -> checked.inviteQr

            is PairInvite.Invalid -> {
                _enrolState.value = EnrolUiState.Error(deviceInfo.value, checked.message)
                return
            }
        }
        // A new link supersedes any in-flight join of an older one; the SAME link (Android
        // re-delivers the launching intent on a recreation) is a no-op in the coordinator.
        // The steps are EnrolAdvance's: the same-phone path asks this app for nothing.
        val state = _enrolState.value
        when (EnrolAdvance.onInvite(state)) {
            EnrolAdvance.OnInvite.JOIN -> {
                _parkedInvite.value = null
                if (state is EnrolUiState.Error) _enrolState.value = EnrolUiState.Ready(state.info!!)
                joinPairing(invite, sameDevice = true)
            }

            EnrolAdvance.OnInvite.PROVISION_THEN_JOIN -> {
                // The fingerprint prompt has its reason on screen (the parked-invite card),
                // so the key is created without a tap; continueParkedInvite() joins after.
                _parkedInvite.value = invite
                provisionDevice()
            }

            EnrolAdvance.OnInvite.PARK -> {
                _parkedInvite.value = invite
                if (state is EnrolUiState.Joining || state is EnrolUiState.CompareSas) {
                    // A pairing in flight: the new link wins (the coordinator dedupes the same one).
                    val info = deviceInfo.value
                    if (info != null) {
                        _parkedInvite.value = null
                        joinPairing(invite, sameDevice = true)
                    }
                }
            }

            EnrolAdvance.OnInvite.REFUSE -> {
                _parkedInvite.value = null
                // Enrolled, or enrolled with its key Locked: either way it holds an admission.
                _enrolState.value = EnrolUiState.Error(
                    (state as? EnrolUiState.Enrolled)?.info ?: (state as EnrolUiState.Locked).info,
                    "This phone is already enrolled as a device. Forget the enrolment first if you want " +
                        "to join a new invite.",
                )
            }
        }
    }

    /** Join the parked invite, if any, now that the phone is [EnrolUiState.Ready]. */
    private fun continueParkedInvite() {
        val invite = _parkedInvite.value ?: return
        if (_enrolState.value !is EnrolUiState.Ready) return
        _parkedInvite.value = null
        joinPairing(invite, sameDevice = true)
    }

    /** A `heyarr-mobile://pair` link that was ours but unusable: say so on the Enrol screen. */
    fun rejectInviteLink(message: String) {
        _enrolState.value = EnrolUiState.Error(deviceInfo.value, message)
    }

    /** The user dismissed a parked invite without joining it. */
    fun discardParkedInvite() {
        _parkedInvite.value = null
    }

    /** First run: generate + seal the device keys (shows the user-presence prompt). */
    fun provisionDevice() {
        val ring = keyring ?: return
        scope.launch {
            _enrolState.value = EnrolUiState.Loading
            val result = withContext(Dispatchers.IO) { runCatching { ring.info() } }
            result.onSuccess { info ->
                deviceInfo.value = info
                _enrolState.value = EnrolUiState.Ready(info)
                if (pairing.state.value !is PairingState.Idle) reflectPairing(pairing.state.value)
                continueParkedInvite()
            }.onFailure {
                // The library's message rides along as the note: on a first key creation it says
                // when the cause may be a missing secure lock screen.
                _enrolState.value = custodyStateOr(it, note = "Could not create the device key: ${it.message}") { e ->
                    EnrolUiState.Error(null, "could not create the device key: ${e.message}")
                }
            }
        }
    }

    /**
     * The custody screen for a `CustodyLostException` in [error], else [other]. A retryable one
     * counts toward the bounded way out ([custodyFailures]); a lost one needs no counting.
     */
    private fun custodyStateOr(
        error: Throwable,
        note: String? = null,
        other: (Throwable) -> EnrolUiState,
    ): EnrolUiState {
        val lost = EnrolAdvance.custodyProblem(error) ?: return other(error)
        val offerReset = lost.retryable && custodyFailures.onFailure()
        deviceInfo.value = null
        return EnrolAdvance.custodyState(lost.reason, offerReset, note)
    }

    /**
     * Custody failed somewhere other than this screen's own reads: the transport's membership
     * header. A key gone for good shows here as lost, rather than as a generic network error.
     *
     * A retryable one is shown only while the phone has no live Device credential. Signed in, the
     * requests keep working with the credential already minted, so one hiccup reading the header's
     * ops must not replace [EnrolUiState.Enrolled] with a custody screen that says the phone
     * browses as a guest; it is logged, not counted. If the keys really are unavailable, the next
     * signature (a re-adopt) says so.
     */
    fun reportCustodyFailure(error: Throwable) {
        val problem = EnrolAdvance.custodyProblem(error) ?: return
        if (problem.retryable && host.deviceCredential != null) {
            log("custody unavailable while signed in, not shown: ${problem.reason}")
            return
        }
        _enrolState.value = custodyStateOr(error) { _enrolState.value }
    }

    /** "Try again" on [EnrolUiState.CustodyUnavailable]: read the keys again (no reset, no prompt). */
    private fun retryCustody() {
        val ring = keyring ?: return
        _enrolState.value = EnrolUiState.Loading
        readDevice(ring)
    }

    /**
     * Discard this phone's device custody and start again, after the user confirmed it on screen
     * ([EnrolUiState.CustodyLost], or a persistent [EnrolUiState.CustodyUnavailable]). Deletes both
     * device keys and the admission (custody-android's `resetCustody`) and signs the app out to
     * guest browsing; the phone then pairs in as a new device, and the identity keeps listing the
     * old one until a member removes it.
     *
     * Decided again here, on the CURRENT state ([EnrolAdvance.resetAllowed]): a confirmation opened
     * on a lost key that is confirmed after the state moved on (a recreation, a key that came back)
     * resets nothing. A reset that did not finish stays on the custody screen with a note, so the
     * button is still there; running it again finishes the job. A parked invite survives, and joins
     * once the new key exists.
     */
    fun resetCustody() {
        val before = _enrolState.value
        if (!EnrolAdvance.resetAllowed(before)) {
            log("custody reset ignored: not offered in ${before::class.simpleName}")
            return
        }
        val reset = resetKeys ?: keyring?.let { ring -> { ring.resetCustody() } }
        if (reset == null || resetting) return
        resetting = true
        pairing.cancel()
        showingPairing = false
        scope.launch {
            _enrolState.value = EnrolUiState.Loading
            val done = withContext(Dispatchers.IO) { runCatching { reset() } }
            resetting = false
            done.onSuccess {
                custodyFailures.clear()
                host.deviceCredential = null
                deviceInfo.value = null
                _enrolState.value = EnrolUiState.Unprovisioned
                host.signOut()
                // A parked invite survives: create the new key straight away, as a fresh link on
                // Unprovisioned does (EnrolAdvance.OnInvite.PROVISION_THEN_JOIN; the parked-invite
                // card says why the prompt shows), and join it once the key exists.
                if (_parkedInvite.value != null) provisionDevice()
            }.onFailure {
                val note = "The reset did not finish (${it.message}). Try it again."
                _enrolState.value = when (before) {
                    is EnrolUiState.CustodyLost -> before.copy(note = note)
                    is EnrolUiState.CustodyUnavailable -> before.copy(note = note)
                    else -> before
                }
            }
        }
    }

    /** True while a confirmed reset runs, so a quick second confirm never queues a second one. */
    private var resetting = false

    /** True while a sign-in with the stored admission is in flight, so a second tap never stacks a second prompt. */
    private var adopting = false

    /**
     * Switch the app to the Device credential of the stored admission in [info] (its admitting
     * op): mint the first proof — which shows the fingerprint prompt when the key's 1-hour
     * window has lapsed — and load the library. [identity] is the keyring's; a parameter so the
     * locked-key path is unit-tested without a Keystore. True when the phone signed in.
     *
     * A prompt that is dismissed or fails leaves [EnrolUiState.Locked] ([EnrolAdvance.afterAdoptFailed])
     * and returns false. Nothing calls this again by itself: the next prompt is the user's
     * "Unlock" ([unlockDevice]), so a cancelled prompt is never answered with another one.
     */
    internal suspend fun adoptStored(info: DeviceKeyInfo, identity: () -> DeviceIdentity): Boolean {
        val certToken = info.certToken
        if (certToken == null || adopting) return false
        adopting = true
        return try {
            deviceInfo.value = info
            if (_enrolState.value is EnrolUiState.Locked) {
                _enrolState.value = EnrolUiState.Locked(info, unlocking = true)
            }
            val adopted = withContext(Dispatchers.IO) {
                runCatching {
                    // Short proofs at the library default (PossessionProof.DEFAULT_TTL_SECONDS,
                    // 2 min; reused for ttl − skew): the device key's 1-hour user-auth window
                    // (DeviceKeyring.USER_AUTH_VALIDITY_SECONDS) lets each re-mint sign silently,
                    // so a short proof no longer costs a biometric — heyarr-core#444.
                    val live = DeviceCredential(
                        certToken = certToken,
                        signer = identity().asSigner(),
                        clock = { System.currentTimeMillis() / MILLIS_PER_SECOND },
                    )
                    val first = live.current() // mints the first proof — may prompt
                    live to Credential.Device(first.cert, first.proof)
                }
            }
            adopted.onSuccess { (live, cred) ->
                // The key signed: whatever run of unavailable custody there was is over.
                custodyFailures.clear()
                // An invite parked while custody was unavailable cannot be joined by an enrolled
                // phone (receiveInviteLink refuses one): drop it rather than leave it on screen.
                if (_parkedInvite.value != null) {
                    log("parked invite dropped: this phone signed in with its admission")
                    _parkedInvite.value = null
                }
                host.deviceCredential = live
                host.credential = cred
                host.setLoginState(LoginUiState.Approved(user = null))
                _enrolState.value = EnrolUiState.Enrolled(
                    info = info,
                    registration = "Signed in with this device's admission.",
                    needsAdmin = false,
                )
                host.loadSessionAuthority()
            }.onFailure {
                // A signing failure that the custody library named (a key that opens but will not
                // sign, peek() cannot see that) lands on the custody screen and counts.
                _enrolState.value = custodyStateOr(it) { e -> EnrolAdvance.afterAdoptFailed(info, e) }
            }
            adopted.isSuccess
        } finally {
            adopting = false
        }
    }

    /**
     * "Unlock" on a phone whose key is [EnrolUiState.Locked] (the Enrol screen, the shell's
     * banner, Settings → This device): prompt for the fingerprint again and sign in with the
     * stored admission. A no-op while already signed in with it or with no admission; cancelling
     * this prompt too just leaves it Locked, ready for the next tap.
     */
    fun unlockDevice() {
        val ring = keyring ?: return
        val info = deviceInfo.value?.takeIf { it.isEnrolled && host.deviceCredential == null } ?: return
        pairing.dismiss()
        showingPairing = false
        scope.launch { adoptStored(info) { ring.identity() } }
    }

    /**
     * Join a pairing a member device started — the v4 `void-which-binds:pair?…` invite Cruciform
     * or the Mac's `void-which-binds pair-initiate` rendered, scanned with the camera or pasted.
     * (Under ADR-0005 only a member can mint an invite — it names the identity — so
     * this phone, the NEW device, never opens the session itself.) Re-checked here
     * through the library's parser ([PairInvite]) even though the screen already did,
     * so a caller can never push a non-invite into the handshake.
     */
    fun joinPairing(inviteQr: String) = joinPairing(inviteQr, sameDevice = false)

    /**
     * [sameDevice] marks an invite that came from Cruciform on THIS phone (the deep
     * link), so the SAS screen tells the user to switch back to Cruciform to compare
     * and confirm there, rather than to look at "the other device".
     */
    private fun joinPairing(inviteQr: String, sameDevice: Boolean) {
        if (keyring == null) return
        val info = deviceInfo.value ?: return
        val invite = when (val checked = PairInvite.check(inviteQr)) {
            is PairInvite.Valid -> checked.inviteQr

            is PairInvite.Invalid -> {
                _enrolState.value = EnrolUiState.Error(info, checked.message)
                return
            }
        }
        // The pipeline runs in the app-scoped holder, keyed by the invite's session id;
        // this ViewModel's enrolState follows it (reflectPairing).
        pairing.start(invite, sameDevice)
    }

    /**
     * The human saw the SAME code on both screens. The holder then waits — up to the
     * relay session's TTL, SAS still on screen — for the admission Cruciform seals to
     * this device after the human confirms THERE, stores both halves (the op is the
     * credential token, the ops the replica) and registers at the node presenting
     * those ops (`POST /enrol`).
     */
    fun confirmSas() = pairing.confirmMatch()

    /** The codes differ — abort; nothing was signed or received. */
    fun rejectSas() = pairing.rejectMatch()

    /** Cruciform's return leg said it refused this phone's report: stop waiting, say why. */
    fun pairingRefused(session: String, reason: String) = pairing.refuse(session, reason)

    /** Give up on the pairing in flight (the relay wait) and go back to the resting screen. */
    fun cancelPairing() = pairing.cancel()

    /**
     * `POST /enrol` again for a stored admission the node has not accepted (e.g. the proof
     * could not be signed in the background).
     */
    fun registerDevice() = pairing.retryRegister()

    fun retryEnrol() {
        // "Try again" on keys that could not be read reads them again; it never resets.
        if (_enrolState.value is EnrolUiState.CustodyUnavailable) {
            retryCustody()
            return
        }
        // An enrolled phone whose sign-in failed tries the sign-in again, rather than landing
        // on "Enrolled" while it still browses as a guest.
        if (EnrolAdvance.retryAdopts(deviceInfo.value, showingPairing, signedIn = host.deviceCredential != null)) {
            unlockDevice()
            return
        }
        pairing.dismiss()
        showingPairing = false
        _enrolState.value = restingState()
    }

    /**
     * After a `401` on a Device request, before the single re-mint + retry
     * ([DeviceAuthTransport.onUnauthorized]): re-read the identity's membership from
     * the node (`GET /membership/{usr}`, public; a node without it — 404 — teaches
     * nothing and the retry goes ahead), merge it into this device's replica, and
     * evaluate. A device the ops no longer find a member — another member removed
     * it, or its add lapsed — drops its Device credential, moves to the honest
     * [EnrolUiState.Removed] and returns `false`: the 401 stands and nothing loops.
     * Runs on the transport's (IO) thread.
     */
    fun refreshMembership(): Boolean {
        val ring = keyring ?: return true
        // Custody that cannot be read right now (a CustodyLostException) teaches nothing: let the
        // single retry go ahead, and leave reporting it to the Enrol screen's next read.
        val own = runCatching { ring.certToken() }.getOrNull() ?: return true
        val usr = runCatching { ring.userId() }.getOrNull() ?: return true
        val remote = runCatching { MembershipClient(rawTransport, host.baseUrl).fetch(usr) }.getOrNull() ?: return true
        val known = runCatching { ring.knownOps() }.getOrNull() ?: return true
        val merged = Membership.merge(known, remote)
        runCatching { ring.saveOps(merged) }
        val view = runCatching { Membership.evaluate(usr, merged, nowSeconds()) }.getOrNull() ?: return true
        val self = runCatching { MembershipOp.verify(own).device }.getOrNull() ?: return true
        if (view.isMember(self)) return true

        val why = when {
            self in view.removed -> "Another member of your identity removed this device."

            view.rejected[MembershipOp.hash(own)]?.contains("expired") == true ||
                view.ineffective[MembershipOp.hash(own)]?.contains("expired") == true ->
                "This device's admission has expired."

            else ->
                "This device is no longer a member of the identity " +
                    "(${view.rejected[
                        MembershipOp.hash(
                            own,
                        ),
                    ] ?: view.ineffective[MembershipOp.hash(own)] ?: "not admitted"})."
        }
        host.deviceCredential = null
        host.credential = null
        deviceInfo.value = runCatching { ring.info() }.getOrNull() ?: deviceInfo.value
        _enrolState.value = EnrolUiState.Removed(deviceInfo.value ?: return false, why)
        host.setLoginState(LoginUiState.Error("This device was removed from your Voidbind identity. $why"))
        return false
    }

    /** After enrolment: start using the Device credential now. */
    fun useDeviceCredential() {
        val ring = keyring ?: return
        val info = deviceInfo.value?.takeIf { it.isEnrolled } ?: return
        pairing.dismiss()
        showingPairing = false
        scope.launch { adoptStored(info) { ring.identity() } }
    }

    /** Drop the stored admission (keys stay) and fall back to QR login. */
    fun forgetDevice() {
        val ring = keyring ?: return
        pairing.cancel()
        showingPairing = false
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { ring.clearCert() } }
            host.deviceCredential = null
            _parkedInvite.value = null
            val info = withContext(Dispatchers.IO) { runCatching { ring.info() }.getOrNull() }
            deviceInfo.value = info
            _enrolState.value = if (info != null) EnrolUiState.Ready(info) else EnrolUiState.Unprovisioned
            host.signOut()
        }
    }
}

private const val MILLIS_PER_SECOND = 1000L

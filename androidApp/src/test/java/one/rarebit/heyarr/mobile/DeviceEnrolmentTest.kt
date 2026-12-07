package one.rarebit.heyarr.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import one.rarebit.heyarr.mobile.device.CustodyFailureLog
import one.rarebit.heyarr.mobile.device.DeviceEnrolment
import one.rarebit.heyarr.mobile.device.EnrolAdvance
import one.rarebit.heyarr.mobile.device.EnrolClient
import one.rarebit.heyarr.mobile.device.EnrolUiState
import one.rarebit.heyarr.mobile.device.InMemoryCustodyFailureStore
import one.rarebit.heyarr.mobile.device.InMemoryPendingPairingStore
import one.rarebit.heyarr.mobile.device.OncePerProcess
import one.rarebit.heyarr.mobile.device.PairingCoordinator
import one.rarebit.heyarr.mobile.device.PairingSteps
import one.rarebit.heyarr.mobile.login.LoginUiState
import one.rarebit.heyarr.mobile.personalstate.DevicePersonalState
import one.rarebit.heyarr.mobile.personalstate.InMemorySpaceRegistry
import one.rarebit.spaces.core.auth.Credential
import one.rarebit.spaces.core.net.HttpResponse
import one.rarebit.spaces.core.net.HttpTransport
import one.rarebit.voidwhichbinds.AuthenticationRequiredException
import one.rarebit.voidwhichbinds.DeviceIdentity
import one.rarebit.voidwhichbinds.Ed25519Signer
import one.rarebit.voidwhichbinds.Invite
import one.rarebit.voidwhichbinds.auth.DeviceCredential
import one.rarebit.voidwhichbinds.custody.android.CustodyLostException
import one.rarebit.voidwhichbinds.custody.android.DeviceKeyInfo
import one.rarebit.voidwhichbinds.custody.android.KeyTier
import one.rarebit.voidwhichbinds.custody.android.PairInvite
import one.rarebit.voidwhichbinds.flow.PairingFailureKind
import one.rarebit.voidwhichbinds.flow.PairingOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The enrolment half split out of AppViewModel: the paths that need no keyring (a link
 * before the keys are read, a refused link, the 401 hook before attach) behave as the
 * ViewModel's inline code did, and never touch the session side.
 */
class DeviceEnrolmentTest {

    private object NoSteps : PairingSteps {
        private const val WHY = "no pairing in this test"
        private val failed = PairingOutcome.Failed(PairingFailureKind.PROTOCOL, WHY, "")
        override suspend fun handshake(
            inviteQr: String,
            deadlineMillis: Long,
        ): PairingOutcome<PairingSteps.Handshaked> = failed
        override suspend fun receive(deadlineMillis: Long): PairingOutcome<String> = failed
        override suspend fun register(op: String): EnrolClient.Outcome = EnrolClient.Outcome.Failed(WHY)
    }

    /** Records every session-side call, so a test can assert enrolment made none. */
    private class RecordingHost : DeviceEnrolment.Host {
        val calls = mutableListOf<String>()
        override val baseUrl: String = "https://heyarr.example.test:7777"
        override var deviceCredential: DeviceCredential? = null
            set(value) {
                calls += "deviceCredential"
                field = value
            }
        override var credential: Credential? = null
            set(value) {
                calls += "credential"
                field = value
            }

        // Not `loginState`: a property's generated setter would clash with setLoginState on the JVM.
        var lastLoginState: LoginUiState? = null
        override fun setLoginState(state: LoginUiState) {
            calls += "login"
            lastLoginState = state
        }
        override fun loadSessionAuthority() {
            calls += "authority"
        }
        override fun startGuestBrowsing() {
            calls += "guest"
        }
        override fun signOut() {
            calls += "signOut"
        }
    }

    private val noHttp = object : HttpTransport {
        override fun get(url: String, headers: Map<String, String>): HttpResponse = error("no network in this test")
        override fun post(
            url: String,
            body: String?,
            contentType: String?,
            headers: Map<String, String>,
        ): HttpResponse = error("no network in this test")
    }

    private val host = RecordingHost()
    private val logged = mutableListOf<String>()

    private val enrolment = DeviceEnrolment(
        scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob()),
        pairing = PairingCoordinator(
            scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob()),
            store = InMemoryPendingPairingStore(),
            steps = { NoSteps },
        ),
        rawTransport = noHttp,
        host = host,
        log = { logged += it },
    )

    private val invite = Invite.encode(
        "http://192.0.2.10:8788",
        "sess",
        ByteArray(32) { it.toByte() },
        "ed25519:" + "ab".repeat(32),
    )

    @Test fun startsLoadingWithNothingParked() {
        assertEquals(EnrolUiState.Loading, enrolment.enrolState.value)
        assertNull(enrolment.parkedInvite.value)
        assertNull(enrolment.keyring)
    }

    @Test fun anInvalidLinkIsShownWithTheParsersReason() {
        enrolment.receiveInviteLink("not an invite")
        val expected = (PairInvite.check("not an invite") as PairInvite.Invalid).message
        assertEquals(EnrolUiState.Error(null, expected), enrolment.enrolState.value)
        assertTrue("no session-side effect", host.calls.isEmpty())
    }

    @Test fun aRejectedLinkSaysWhy() {
        enrolment.rejectInviteLink("that link was not for this app")
        assertEquals(EnrolUiState.Error(null, "that link was not for this app"), enrolment.enrolState.value)
    }

    @Test fun aValidLinkBeforeTheKeysAreReadIsParkedThenDiscardable() {
        enrolment.receiveInviteLink(invite)
        assertEquals("parked until the keys are read", invite, enrolment.parkedInvite.value)
        assertEquals(EnrolUiState.Loading, enrolment.enrolState.value)
        enrolment.discardParkedInvite()
        assertNull(enrolment.parkedInvite.value)
        assertTrue(host.calls.isEmpty())
    }

    @Test fun theUnauthorizedHookBeforeAttachLetsTheRetryGoAhead() {
        assertTrue("no keyring: nothing learned, retry", enrolment.refreshMembership())
        assertTrue(host.calls.isEmpty())
    }

    // ── a node change (heyarr-kmp#185) ────────────────────────────────────────────

    /** A live Device credential whose signer must never run: keeping it must not re-mint. */
    private fun liveDevice() = DeviceCredential(
        certToken = "eyJ2IjoyfQ.c2ln",
        signer = Ed25519Signer { error("a node change must not re-mint the device proof") },
        clock = { 1_000_000L },
    )

    @Test fun aNodeChangeKeepsTheLiveDeviceCredentialAndRereadsTheAuthority() {
        val live = liveDevice()
        val cred = Credential.Device("eyJ2IjoyfQ.c2ln", "proof")
        host.deviceCredential = live
        host.credential = cred
        host.calls.clear()

        enrolment.onNodeChanged()

        assertSame("the device credential is node-independent: kept", live, host.deviceCredential)
        assertSame("still presenting the Device credential", cred, host.credential)
        assertEquals("only the new node's authority is read", listOf("authority"), host.calls)
        assertFalse("never the explicit sign-out", "signOut" in host.calls)
    }

    @Test fun aNodeChangeDropsAQrSessionAndBrowsesAsGuestWithoutAStoredAdmission() {
        host.credential = Credential.Session("tok")
        host.calls.clear()

        enrolment.onNodeChanged()

        assertNull("the QR session is only good at the node that minted it", host.credential)
        assertNull(host.deviceCredential)
        assertEquals(LoginUiState.Idle, host.lastLoginState)
        // No live device credential: guest, never a silent re-adopt of the stored admission.
        assertEquals("guest", host.calls.last())
        assertFalse("never the explicit sign-out", "signOut" in host.calls)
    }

    @Test fun aNodeChangeDropsAStaleDeviceShapeWithNoLiveCredential() {
        // A Device-shaped credential without the live one behind it cannot sign anything at
        // the new node: drop it and browse as a guest.
        host.credential = Credential.Device("eyJ2IjoyfQ.c2ln", "proof")
        host.calls.clear()

        enrolment.onNodeChanged()

        assertNull(host.credential)
        assertEquals("guest", host.calls.last())
    }

    @Test fun personalStateNeedsTheDeviceKeys() {
        val ps = DevicePersonalState(noHttp, InMemorySpaceRegistry(), keyring = { null })
        assertNull(ps.coordinator("https://heyarr.example.test:7777", Credential.Guest))
    }

    // ── an enrolled phone whose key is locked (heyarr-kmp#243) ─────────────────────

    private val enrolledInfo = DeviceKeyInfo("ed25519:aa", "x25519:bb", KeyTier.TEE, certToken = "eyJ2IjoyfQ.c2ln")

    /**
     * A device identity whose signer answers from [outcomes] in turn: null signs (a real
     * Ed25519 signature), an exception is thrown as the key store would — an
     * [AuthenticationRequiredException] is the fingerprint prompt being dismissed. Every
     * signature asked for is counted in [signs], so a test can see nothing re-prompted.
     */
    private inner class ScriptedKey(vararg outcomes: Throwable?) {
        private val script = ArrayDeque(outcomes.toList())
        var signs = 0
        val seenDuringSign = mutableListOf<EnrolUiState>()
        fun identity() = DeviceIdentity(ByteArray(32), ByteArray(32), ByteArray(32)) { message ->
            signs++
            seenDuringSign += enrolment.enrolState.value
            script.removeFirstOrNull()?.let { throw it }
            JdkEd25519.sign(ByteArray(32) { 0x02 }, message)
        }
    }

    private fun dismissed() = AuthenticationRequiredException("user authentication required")

    @Test fun aDismissedPromptLeavesThePhoneLockedAndAsksNothingMore() {
        val key = ScriptedKey(dismissed())

        val signedIn = runBlocking { enrolment.adoptStored(enrolledInfo, key::identity) }

        assertFalse(signedIn)
        assertEquals(EnrolUiState.Locked(enrolledInfo), enrolment.enrolState.value)
        assertEquals("one prompt, never a loop of them", 1, key.signs)
        assertNull("no credential: browsing as a guest", host.credential)
        assertNull(host.deviceCredential)
        assertTrue("nothing signed in, so nothing loaded as signed in", host.calls.isEmpty())
    }

    @Test fun unlockingAgainAfterASecondCancelStaysRecoverableThenSignsIn() {
        val key = ScriptedKey(dismissed(), dismissed(), null)

        runBlocking { enrolment.adoptStored(enrolledInfo, key::identity) } // at launch
        assertEquals(EnrolUiState.Locked(enrolledInfo), enrolment.enrolState.value)

        // "Unlock", and cancel that prompt too: still Locked, still offering Unlock.
        assertFalse(runBlocking { enrolment.adoptStored(enrolledInfo, key::identity) })
        assertEquals(EnrolUiState.Locked(enrolledInfo), enrolment.enrolState.value)

        // "Unlock" once more, and confirm it this time.
        assertTrue(runBlocking { enrolment.adoptStored(enrolledInfo, key::identity) })
        assertEquals(
            "the prompt is up while unlocking",
            EnrolUiState.Locked(enrolledInfo, unlocking = true),
            key.seenDuringSign.last(),
        )
        assertTrue(enrolment.enrolState.value is EnrolUiState.Enrolled)
        assertTrue(host.credential is Credential.Device)
        assertEquals("eyJ2IjoyfQ.c2ln", host.deviceCredential?.certToken)
        assertEquals(LoginUiState.Approved(user = null), host.lastLoginState)
        assertEquals(listOf("deviceCredential", "credential", "login", "authority"), host.calls)
        assertEquals(3, key.signs)
    }

    @Test fun aKeyStoreFaultIsAnErrorThatStillShowsTheEnrolment() {
        val key = ScriptedKey(IllegalStateException("keystore exploded"))

        runBlocking { enrolment.adoptStored(enrolledInfo, key::identity) }

        assertEquals(
            EnrolUiState.Error(enrolledInfo, "could not sign with the device key: keystore exploded"),
            enrolment.enrolState.value,
        )
        assertNull(host.credential)
    }

    @Test fun unlockWithNoKeyringOrNoAdmissionDoesNothing() {
        enrolment.unlockDevice()
        assertEquals(EnrolUiState.Loading, enrolment.enrolState.value)
        assertTrue(host.calls.isEmpty())
        // DeviceKeyInfo is a plain class since custody-android 0.13.0: no copy().
        val unenrolled =
            DeviceKeyInfo(enrolledInfo.deviceKey, enrolledInfo.deviceEncKey, enrolledInfo.tier, certToken = null)
        assertFalse(runBlocking { enrolment.adoptStored(unenrolled) { error("no admission: nothing to sign") } })
    }

    // ── custody the library reports at signing time (custody-android 0.13.0) ───────

    /** custody-android's exception: its constructor is internal, so a test builds it reflectively. */
    private fun custodyLost(reason: CustodyLostException.Reason): CustodyLostException =
        CustodyLostException::class.java
            .getDeclaredConstructor(CustodyLostException.Reason::class.java, String::class.java, Throwable::class.java)
            .apply { isAccessible = true }
            .newInstance(reason, "test", null)

    @Test fun aSigningKeyLostForGoodShowsLostNotAnError() {
        val key = ScriptedKey(custodyLost(CustodyLostException.Reason.SIGNING_KEY_UNDECRYPTABLE))
        assertFalse(runBlocking { enrolment.adoptStored(enrolledInfo, key::identity) })
        assertEquals(
            EnrolUiState.CustodyLost(CustodyLostException.Reason.SIGNING_KEY_UNDECRYPTABLE),
            enrolment.enrolState.value,
        )
        assertNull(host.deviceCredential)
    }

    @Test fun aSigningOnlyFailureThatPersistsReachesTheBoundedWayOut() {
        // peek() works on every start; only signing fails. Three app starts, a day apart.
        val store = InMemoryCustodyFailureStore()
        var now = 1_000_000L
        repeat(3) { start ->
            enrolment.custodyFailures = CustodyFailureLog(store, { now }, OncePerProcess())
            val key = ScriptedKey(custodyLost(CustodyLostException.Reason.SIGNING_KEY_UNAVAILABLE))
            runBlocking { enrolment.adoptStored(enrolledInfo, key::identity) }
            val state = enrolment.enrolState.value as EnrolUiState.CustodyUnavailable
            assertEquals("start ${start + 1}", start == 2, state.offerReset)
            now += CustodyFailureLog.MIN_AGE_MILLIS / 2 + 1
        }
        assertEquals(3, store.starts)
    }

    @Test fun aSuccessfulSignatureEndsTheRunOfFailures() {
        val store = InMemoryCustodyFailureStore()
        enrolment.custodyFailures = CustodyFailureLog(store, { 1L }, OncePerProcess())
        runBlocking {
            enrolment.adoptStored(
                enrolledInfo,
                ScriptedKey(custodyLost(CustodyLostException.Reason.SIGNING_KEY_UNAVAILABLE))::identity,
            )
        }
        assertEquals(1, store.starts)
        runBlocking { enrolment.adoptStored(enrolledInfo, ScriptedKey(null)::identity) }
        assertEquals(0, store.starts)
        assertEquals(0L, store.firstSeenMillis)
    }

    @Test fun aResetIsRefusedUnlessTheCurrentStateOffersIt() {
        // A confirmation opened on a lost key, confirmed after the state moved on: nothing resets.
        runBlocking {
            enrolment.adoptStored(
                enrolledInfo,
                ScriptedKey(custodyLost(CustodyLostException.Reason.SIGNING_KEY_UNAVAILABLE))::identity,
            )
        }
        val unavailable = enrolment.enrolState.value
        assertEquals(
            EnrolUiState.CustodyUnavailable(CustodyLostException.Reason.SIGNING_KEY_UNAVAILABLE, false),
            unavailable,
        )
        enrolment.resetCustody()
        assertEquals("no reset, no forget", unavailable, enrolment.enrolState.value)
        assertTrue(logged.single().startsWith("custody reset ignored"))

        runBlocking { enrolment.adoptStored(enrolledInfo, ScriptedKey(null)::identity) }
        val enrolled = enrolment.enrolState.value
        assertTrue(enrolled is EnrolUiState.Enrolled)
        enrolment.resetCustody()
        assertEquals(enrolled, enrolment.enrolState.value)
        assertNotNull(host.deviceCredential)
        assertEquals(2, logged.size)
    }

    @Test fun custodyReportedFromTheTransportShowsOnTheEnrolScreen() {
        enrolment.reportCustodyFailure(
            RuntimeException("header", custodyLost(CustodyLostException.Reason.SIGNING_WRAP_KEY_MISSING)),
        )
        assertEquals(
            EnrolUiState.CustodyLost(CustodyLostException.Reason.SIGNING_WRAP_KEY_MISSING),
            enrolment.enrolState.value,
        )
        // Anything else is not custody's to report.
        enrolment.reportCustodyFailure(java.io.IOException("network"))
        assertEquals(
            EnrolUiState.CustodyLost(CustodyLostException.Reason.SIGNING_WRAP_KEY_MISSING),
            enrolment.enrolState.value,
        )
    }

    @Test fun oneHeaderReadFailureLeavesASignedInPhoneEnrolled() {
        runBlocking { enrolment.adoptStored(enrolledInfo, ScriptedKey(null)::identity) }
        val enrolled = enrolment.enrolState.value
        assertTrue(enrolled is EnrolUiState.Enrolled)
        enrolment.reportCustodyFailure(
            RuntimeException("header", custodyLost(CustodyLostException.Reason.STATE_UNAVAILABLE)),
        )
        assertEquals("requests still work with the live credential", enrolled, enrolment.enrolState.value)
        assertNotNull(host.deviceCredential)
        assertTrue(logged.single().startsWith("custody unavailable while signed in"))

        // A key gone for good still shows, signed in or not.
        enrolment.reportCustodyFailure(custodyLost(CustodyLostException.Reason.SIGNING_WRAP_KEY_MISSING))
        assertEquals(
            EnrolUiState.CustodyLost(CustodyLostException.Reason.SIGNING_WRAP_KEY_MISSING),
            enrolment.enrolState.value,
        )
    }

    @Test fun aHeaderReadFailureWithNoLiveCredentialShowsUnavailable() {
        enrolment.reportCustodyFailure(custodyLost(CustodyLostException.Reason.STATE_UNAVAILABLE))
        assertEquals(
            EnrolUiState.CustodyUnavailable(CustodyLostException.Reason.STATE_UNAVAILABLE, false),
            enrolment.enrolState.value,
        )
    }

    @Test fun anInviteParkedWhileUnavailableIsDroppedWhenTheRetrySignsIn() {
        runBlocking {
            enrolment.adoptStored(
                enrolledInfo,
                ScriptedKey(custodyLost(CustodyLostException.Reason.SIGNING_KEY_UNAVAILABLE))::identity,
            )
        }
        enrolment.receiveInviteLink(invite)
        assertEquals(invite, enrolment.parkedInvite.value)
        runBlocking { enrolment.adoptStored(enrolledInfo, ScriptedKey(null)::identity) }
        assertTrue(enrolment.enrolState.value is EnrolUiState.Enrolled)
        assertNull("an enrolled phone cannot join it", enrolment.parkedInvite.value)
    }

    /** The reset itself runs on Dispatchers.IO: wait for the state it lands on. */
    private fun awaitState(expected: EnrolUiState) {
        val deadline = System.currentTimeMillis() + 5_000
        while (enrolment.enrolState.value != expected && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertEquals(expected, enrolment.enrolState.value)
    }

    @Test fun anOfferedResetRunsOnceSignsOutAndKeepsTheParkedInvite() {
        val store = InMemoryCustodyFailureStore()
        enrolment.custodyFailures = CustodyFailureLog(store, { 1L }, OncePerProcess())
        runBlocking {
            enrolment.adoptStored(
                enrolledInfo,
                ScriptedKey(custodyLost(CustodyLostException.Reason.SIGNING_KEY_UNDECRYPTABLE))::identity,
            )
        }
        assertTrue(EnrolAdvance.resetAllowed(enrolment.enrolState.value))
        enrolment.receiveInviteLink(invite)
        assertEquals(invite, enrolment.parkedInvite.value)

        var resets = 0
        enrolment.resetKeys = { resets += 1 }
        enrolment.resetCustody()
        awaitState(EnrolUiState.Unprovisioned)
        assertEquals(1, resets)
        assertTrue(host.calls.contains("signOut"))
        assertNull(host.deviceCredential)
        assertEquals("the parked invite survives the reset", invite, enrolment.parkedInvite.value)
        // The confirmation closes: nothing the reset lands on offers another.
        assertFalse(EnrolAdvance.resetAllowed(enrolment.enrolState.value))
        enrolment.resetCustody()
        assertEquals("a second confirm resets nothing", 1, resets)
    }

    @Test fun aSecondConfirmWhileAResetIsQueuedResetsNothing() {
        // On the phone the scope dispatches to the main thread later, so two quick confirms can
        // both arrive before the first reset has moved the state on. A scope that only queues shows it.
        val queued = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val later = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                queued += block
            }
        }
        val slow = DeviceEnrolment(
            scope = CoroutineScope(later + SupervisorJob()),
            pairing = PairingCoordinator(
                scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob()),
                store = InMemoryPendingPairingStore(),
                steps = { NoSteps },
            ),
            rawTransport = noHttp,
            host = RecordingHost(),
            log = { logged += it },
        )
        runBlocking {
            slow.adoptStored(
                enrolledInfo,
                ScriptedKey(custodyLost(CustodyLostException.Reason.SIGNING_KEY_UNDECRYPTABLE))::identity,
            )
        }
        var resets = 0
        slow.resetKeys = { resets += 1 }
        slow.resetCustody()
        slow.resetCustody()
        val deadline = System.currentTimeMillis() + 5_000
        while (slow.enrolState.value != EnrolUiState.Unprovisioned && System.currentTimeMillis() < deadline) {
            queued.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS)?.run()
        }
        assertEquals(EnrolUiState.Unprovisioned, slow.enrolState.value)
        assertEquals(1, resets)
    }
}

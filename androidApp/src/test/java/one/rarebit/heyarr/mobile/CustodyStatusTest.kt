package one.rarebit.heyarr.mobile

import one.rarebit.heyarr.mobile.device.CustodyFailureLog
import one.rarebit.heyarr.mobile.device.EnrolAdvance
import one.rarebit.heyarr.mobile.device.EnrolUiState
import one.rarebit.heyarr.mobile.device.InMemoryCustodyFailureStore
import one.rarebit.heyarr.mobile.device.OncePerProcess
import one.rarebit.voidwhichbinds.custody.android.CustodyLostException.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The custody library's retry-vs-reset contract as the Enrol screen applies it: a lost key is
 * "set up again"; a retryable failure is "try again", with a reset offered only once it has lasted
 * at least three app starts and a day. An invite that arrives meanwhile waits.
 */
class CustodyStatusTest {
    private var now = 1_000_000L
    private val store = InMemoryCustodyFailureStore()

    @Test
    fun lostReasonsSetUpAgainAndRetryableOnesRetry() {
        for (reason in Reason.entries) {
            val state = EnrolAdvance.custodyState(reason, offerReset = false)
            if (reason.retryable) {
                assertEquals(reason.name, EnrolUiState.CustodyUnavailable(reason, offerReset = false), state)
            } else {
                assertEquals(reason.name, EnrolUiState.CustodyLost(reason), state)
            }
        }
    }

    @Test
    fun anInviteWaitsWhileCustodyCannotBeUsed() {
        assertEquals(
            EnrolAdvance.OnInvite.PARK,
            EnrolAdvance.onInvite(EnrolUiState.CustodyLost(Reason.SIGNING_WRAP_KEY_MISSING)),
        )
        assertEquals(
            EnrolAdvance.OnInvite.PARK,
            EnrolAdvance.onInvite(EnrolUiState.CustodyUnavailable(Reason.STATE_UNAVAILABLE, offerReset = false)),
        )
    }

    @Test
    fun settingsSaysWhatHappenedToTheKey() {
        assertNotNull(EnrolAdvance.deviceSummary(EnrolUiState.CustodyLost(Reason.SIGNING_WRAP_KEY_MISSING)))
        assertNotNull(
            EnrolAdvance.deviceSummary(EnrolUiState.CustodyUnavailable(Reason.SIGNING_KEY_UNAVAILABLE, false)),
        )
    }

    /** One app start: a new process, so a new once-per-process guard over the same store. */
    private fun start() = CustodyFailureLog(store, { now }, OncePerProcess())

    @Test
    fun aResetIsOfferedOnlyAfterThreeStartsAndMoreThanADay() {
        assertFalse(start().onFailure())
        assertFalse(start().onFailure())
        val third = start()
        assertFalse("three starts, but within the day", third.onFailure())
        now += CustodyFailureLog.MIN_AGE_MILLIS
        assertFalse("exactly a day is not more than a day", third.onFailure())
        now += 1
        assertTrue(third.onFailure())
    }

    @Test
    fun manyFailuresInOneProcessAreOneStart() {
        // Activity recreations (a rotation, a return from Cruciform) re-attach in the same process.
        val process = start()
        repeat(5) { process.onFailure() }
        assertEquals(1, store.starts)
        now += 3 * CustodyFailureLog.MIN_AGE_MILLIS
        assertFalse("one start, however many failures", process.onFailure())
    }

    @Test
    fun theProcessGuardClaimsOnce() {
        val guard = OncePerProcess()
        assertTrue(guard.claim())
        assertFalse(guard.claim())
        assertFalse(guard.claim())
    }

    @Test
    fun aSuccessForgetsTheRun() {
        repeat(3) { start().onFailure() }
        now += CustodyFailureLog.MIN_AGE_MILLIS + 1
        assertTrue(start().onFailure())
        start().clear()
        assertEquals(0L, store.firstSeenMillis)
        assertEquals(0, store.starts)
        assertFalse(start().onFailure())
    }

    @Test
    fun aResetIsAllowedOnlyWhereItIsOffered() {
        assertTrue(EnrolAdvance.resetAllowed(EnrolUiState.CustodyLost(Reason.SIGNING_WRAP_KEY_MISSING)))
        assertTrue(
            EnrolAdvance.resetAllowed(EnrolUiState.CustodyUnavailable(Reason.STATE_UNAVAILABLE, offerReset = true)),
        )
        assertFalse(
            EnrolAdvance.resetAllowed(EnrolUiState.CustodyUnavailable(Reason.STATE_UNAVAILABLE, offerReset = false)),
        )
        assertFalse(EnrolAdvance.resetAllowed(EnrolUiState.Unprovisioned))
        assertFalse(EnrolAdvance.resetAllowed(EnrolUiState.Loading))
    }
}

package one.rarebit.heyarr.mobile

import one.rarebit.heyarr.mobile.device.CustodyFailureLog
import one.rarebit.heyarr.mobile.device.EnrolAdvance
import one.rarebit.heyarr.mobile.device.EnrolUiState
import one.rarebit.heyarr.mobile.device.InMemoryCustodyFailureStore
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
    private val log = CustodyFailureLog(store) { now }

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

    @Test
    fun aResetIsOfferedOnlyAfterThreeStartsAndADay() {
        assertFalse(log.onStartFailure())
        assertFalse(log.onStartFailure())
        assertFalse("three starts, but within the day", log.onStartFailure())
        now += CustodyFailureLog.MIN_AGE_MILLIS - 1
        assertFalse(log.onFailure())
        now += 1
        assertTrue(log.onFailure())
    }

    @Test
    fun aDayAloneIsNotEnoughAndASuccessForgetsTheRun() {
        assertFalse(log.onStartFailure())
        now += 3 * CustodyFailureLog.MIN_AGE_MILLIS
        assertFalse("one start, however long ago", log.onFailure())
        repeat(2) { log.onStartFailure() }
        assertTrue(log.onFailure())
        log.clear()
        assertEquals(0L, store.firstSeenMillis)
        assertEquals(0, store.starts)
        assertFalse(log.onStartFailure())
    }
}

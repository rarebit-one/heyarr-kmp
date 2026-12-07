package one.rarebit.heyarr.mobile.device

import android.content.Context
import android.content.SharedPreferences

/** Where [CustodyFailureLog] keeps its two numbers across app starts. */
interface CustodyFailureStore {
    /** When the current run of retryable custody failures was first seen (epoch millis), or 0 for none. */
    var firstSeenMillis: Long

    /** How many app starts in a row found the device keys unavailable. */
    var starts: Int
}

/** For tests and previews: forgets everything with the process. */
class InMemoryCustodyFailureStore : CustodyFailureStore {
    override var firstSeenMillis = 0L
    override var starts = 0
}

/**
 * True the first time it is asked in this process, false ever after. An app start is a new
 * process: an Activity recreation (a rotation, a return from Cruciform) re-attaches the device but
 * is the same start, so it must not count again.
 */
class OncePerProcess {
    private val claimed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun claim(): Boolean = claimed.compareAndSet(false, true)

    companion object {
        /** The one guard [CustodyFailureLog] uses on the phone: lives as long as the process. */
        val custodyStarts = OncePerProcess()
    }
}

/**
 * The custody library's bounded way out of a retryable failure that will not clear
 * (void-which-binds-custody-android's README, "Retry or reset"): only after the device keys have
 * been unavailable in at least [MIN_STARTS] app starts, and for more than [MIN_AGE_MILLIS], may
 * the app offer an advanced reset, behind an explicit confirmation. Reading the keys
 * (`peek()`) and signing with them both report here, so a key that opens but will not sign still
 * reaches the way out. Only a successful signature (or a reset) forgets the run. Nothing resets
 * on its own.
 */
class CustodyFailureLog(
    private val store: CustodyFailureStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val thisProcess: OncePerProcess = OncePerProcess.custodyStarts,
) {
    /** The keys were unavailable (read or sign). True when a reset may now be offered. */
    fun onFailure(): Boolean {
        if (store.firstSeenMillis == 0L) store.firstSeenMillis = clock()
        // The first failure in a process is that app start's; later ones in it are not new starts.
        if (thisProcess.claim()) store.starts += 1
        return persistent()
    }

    /** The device key signed (or custody was reset): the run of failures is over. */
    fun clear() {
        store.firstSeenMillis = 0L
        store.starts = 0
    }

    private fun persistent() = store.starts >= MIN_STARTS && clock() - store.firstSeenMillis > MIN_AGE_MILLIS

    companion object {
        const val MIN_STARTS = 3
        const val MIN_AGE_MILLIS = 24L * 60 * 60 * 1000
    }
}

/** [CustodyFailureStore] in app-private SharedPreferences. Two numbers; nothing secret. */
class PrefsCustodyFailureStore(context: Context) : CustodyFailureStore {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override var firstSeenMillis: Long
        get() = prefs.getLong(KEY_FIRST_SEEN, 0L)
        set(value) = prefs.edit().putLong(KEY_FIRST_SEEN, value).apply()

    override var starts: Int
        get() = prefs.getInt(KEY_STARTS, 0)
        set(value) = prefs.edit().putInt(KEY_STARTS, value).apply()

    private companion object {
        const val FILE = "custody-health"
        const val KEY_FIRST_SEEN = "unavailable_since"
        const val KEY_STARTS = "unavailable_starts"
    }
}

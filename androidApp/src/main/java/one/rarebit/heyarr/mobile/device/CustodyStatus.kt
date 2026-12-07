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
 * The custody library's bounded way out of a retryable failure that will not clear
 * (void-which-binds-custody-android's README, "Retry or reset"): only after at least [MIN_STARTS]
 * app starts and [MIN_AGE_MILLIS] of the keys being unavailable may the app offer an advanced
 * reset, behind an explicit confirmation. Any success forgets the run. Nothing resets on its own.
 */
class CustodyFailureLog(
    private val store: CustodyFailureStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** An app start found the keys unavailable. True when a reset may now be offered. */
    fun onStartFailure(): Boolean {
        if (store.firstSeenMillis == 0L) store.firstSeenMillis = clock()
        store.starts += 1
        return persistent()
    }

    /** A later read found them unavailable too (not a new start). */
    fun onFailure(): Boolean {
        if (store.firstSeenMillis == 0L) store.firstSeenMillis = clock()
        return persistent()
    }

    fun clear() {
        store.firstSeenMillis = 0L
        store.starts = 0
    }

    private fun persistent() = store.starts >= MIN_STARTS && clock() - store.firstSeenMillis >= MIN_AGE_MILLIS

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

package su.svwin.ui.connect

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import su.svwin.core.NativeCore

/** One bandit decision: the sampled server order and whether it is warm. */
data class BanditRanking(
    /** Keys best-first, at most [AUTO_BANDIT_TOP_CANDIDATES] when warm. */
    val order: List<String>,
    /** True while the posterior has too little evidence to trust. */
    val cold: Boolean,
)

/**
 * Memory of past server choices for full auto mode.
 *
 * [rank] returns the Thompson-sampled order of [keys] (a cold ranking means
 * "use the plain ping/speed selection"); [record] feeds one finished attempt
 * back into the posterior. Implementations must be safe to call from the
 * selector's background dispatcher.
 */
interface AutoBandit {
    fun rank(keys: List<String>): BanditRanking
    fun record(key: String, success: Boolean, mbps: Double?, rttMs: Double?)

    /** Drops the learned posterior (a replaced subscription starts clean). */
    fun reset() {}

    /**
     * Deterministic preference order for failover: the same posterior as
     * [rank] but without a random sample, and a server cooling down after a
     * live failure goes last. The default (no bandit) keeps the input order.
     */
    fun preferred(keys: List<String>): List<String> = keys
}

/**
 * [AutoBandit] backed by the Rust Thompson sampler
 * ([NativeCore.banditRank]/[NativeCore.banditRecord]) with the posterior
 * persisted by [BanditStateStore].
 *
 * The bandit is an optimization, never a requirement: a missing native
 * symbol (older `.so`) or a corrupt state degrades to a cold ranking, which
 * is exactly the current ping/speed selection.
 */
class NativeAutoBandit(
    private val store: BanditStateStore,
    private val seed: Long = System.nanoTime(),
    private val nowSecs: () -> Long = { System.currentTimeMillis() / 1000L },
) : AutoBandit {

    /** Serializes load-modify-save: the selector and the VPN service share one instance. */
    private val stateLock = Any()

    /**
     * Draw counter mixed into the sampler seed. The posterior is persisted but
     * the sampler state is not, so reusing one seed would replay the exact
     * same Thompson draws for an unchanged posterior - the same three servers
     * probed every run, with no exploration between them.
     */
    private var draw = 0L

    override fun rank(keys: List<String>): BanditRanking = synchronized(stateLock) {
        if (keys.isEmpty()) return BanditRanking(emptyList(), cold = true)
        val state = store.load()
        val callSeed = seed + draw++
        val document = runCatching {
            JSONObject(
                NativeCore.banditRank(
                    state,
                    JSONArray(keys).toString(),
                    AUTO_BANDIT_TOP_CANDIDATES,
                    callSeed,
                ),
            )
        }.getOrNull() ?: return BanditRanking(keys, cold = true)
        store.save(document.optString("state", state))
        val order = document.optJSONArray("order")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                array.optString(index).takeIf(String::isNotEmpty)
            }
        }.orEmpty()
        BanditRanking(
            order = order.ifEmpty { keys },
            cold = document.optBoolean("cold", true),
        )
    }

    override fun preferred(keys: List<String>): List<String> = synchronized(stateLock) {
        if (keys.isEmpty()) return keys
        val state = store.load()
        val document = runCatching {
            JSONObject(
                NativeCore.banditPreferred(
                    state,
                    JSONArray(keys).toString(),
                    nowSecs(),
                ),
            )
        }.getOrNull() ?: return keys
        preferredOrderFromNative(document.toString(), keys)
    }

    override fun record(key: String, success: Boolean, mbps: Double?, rttMs: Double?) {
        if (key.isEmpty()) return
        synchronized(stateLock) {
            val state = store.load()
            val updated = runCatching {
                NativeCore.banditRecord(state, key, success, mbps ?: -1.0, rttMs ?: -1.0)
            }.getOrNull() ?: return
            store.save(updated)
        }
    }

    override fun reset() {
        synchronized(stateLock) { store.clear() }
    }
}

/**
 * Parses `banditPreferred` JSON (`{"order": [...], "cold": Boolean}`) into a
 * full permutation of [keys]: unknown entries are dropped and keys missing
 * from the native order keep their input order at the end.
 */
internal fun preferredOrderFromNative(json: String, keys: List<String>): List<String> {
    val document = runCatching { JSONObject(json) }.getOrNull() ?: return keys
    val known = keys.toSet()
    val order = document.optJSONArray("order")?.let { array ->
        (0 until array.length())
            .mapNotNull { index -> array.optString(index).takeIf { it in known } }
            .distinct()
    }.orEmpty()
    return order + keys.filterNot { it in order }
}

/**
 * Persists the bandit state document as a private string in
 * SharedPreferences. It holds server tags and Beta posteriors only: no
 * subscription URL, token or identity ever reaches it.
 */
class BanditStateStore(context: Context) {

    private val preferences =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    /** The persisted state document, or `""` for a fresh selector. */
    fun load(): String = preferences.getString(KEY_STATE, null).orEmpty()

    /** Replaces the persisted state; an empty document is ignored. */
    fun save(state: String) {
        if (state.isEmpty()) return
        preferences.edit().putString(KEY_STATE, state).apply()
    }

    /** Forgets all posteriors. */
    fun clear() {
        preferences.edit().remove(KEY_STATE).apply()
    }

    private companion object {
        const val PREFERENCES = "svwin_auto_bandit"
        const val KEY_STATE = "state"
    }
}

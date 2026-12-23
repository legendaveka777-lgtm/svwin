package su.svwin.data

import org.json.JSONObject

/** Traffic/expiry counters from the `subscription-userinfo` meta header. */
data class SubscriptionUserinfo(
    val upload: Long? = null,
    val download: Long? = null,
    val total: Long? = null,
    val expire: Long? = null,
)

/**
 * Traffic allowance of a subscription, persisted from `subscription-userinfo`.
 *
 * Sizes are bytes. [usedBytes] is the provider's upload + download at the time
 * the subscription was saved; the bytes used afterwards come from the live
 * session counter passed to [remainingAfter].
 */
data class SubscriptionTraffic(
    val totalBytes: Long? = null,
    val usedBytes: Long? = null,
    val expireEpochSeconds: Long? = null,
    val updatedAtMillis: Long? = null,
) {
    /** Panels signal "no quota" with `total=0`. */
    val unlimited: Boolean get() = totalBytes == 0L

    /**
     * Bytes left after [sessionBytes] used since the subscription was saved.
     * `null` when no limit is known (missing total or an unlimited plan).
     */
    fun remainingAfter(sessionBytes: Long = 0): Long? {
        val total = totalBytes ?: return null
        if (total <= 0) return null
        val used = saturatingAdd(usedBytes ?: 0, sessionBytes.coerceAtLeast(0))
        return (total - used).coerceAtLeast(0)
    }

    /** Share of the allowance used, for the progress bar; `null` without a limit. */
    fun usedFractionAfter(sessionBytes: Long = 0): Float? {
        val total = totalBytes ?: return null
        if (total <= 0) return null
        val used = saturatingAdd(usedBytes ?: 0, sessionBytes.coerceAtLeast(0))
        return (used.toDouble() / total).coerceIn(0.0, 1.0).toFloat()
    }

    /** Whether the provider's expiry timestamp has passed at [nowEpochSeconds]. */
    fun isExpired(nowEpochSeconds: Long): Boolean =
        expireEpochSeconds?.let { it > 0 && it <= nowEpochSeconds } == true
}

/** Converts the header counters to the persisted traffic model. */
fun SubscriptionUserinfo.toTraffic(updatedAtMillis: Long? = null): SubscriptionTraffic =
    SubscriptionTraffic(
        totalBytes = total,
        usedBytes = when {
            upload == null && download == null -> null
            else -> saturatingAdd(upload ?: 0, download ?: 0)
        },
        expireEpochSeconds = expire,
        updatedAtMillis = updatedAtMillis,
    )

/** Adds non-negative counters without overflowing at the `u64` contract edge. */
private fun saturatingAdd(a: Long, b: Long): Long =
    if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

/** Meta parameters of a subscription (`subscription-loaded-v1.meta`). */
data class SubscriptionMeta(
    val title: String? = null,
    val updateIntervalHours: Long? = null,
    val userinfo: SubscriptionUserinfo? = null,
    val supportUrl: String? = null,
    val webPageUrl: String? = null,
    val fallbackUrl: String? = null,
    val host: String? = null,
)

/**
 * One server entry of a subscription.
 *
 * [raw] is the normalized Xray-JSON outbound (`contracts/jni.md`): always an
 * object, for share-link entries too, and it already carries the final [tag].
 * [name] is the display name reported by the core (`outbounds[].name`), when
 * the subscription provides one.
 */
data class SubscriptionOutbound(
    val tag: String,
    val protocol: String,
    val raw: JSONObject? = null,
    val name: String? = null,
    /**
     * Id of the subscription this server came from, when the list is a
     * projection of one or more saved records. `null` for a single-state
     * reader that never knew its record. Tags are unique only within one
     * subscription, so this id is what disambiguates two servers called the
     * same; the [tag] itself stays the provider's tag for config building.
     */
    val subscriptionId: String? = null,
)

/** Parsed `subscription-loaded-v1` document. */
data class LoadedSubscription(
    val identity: String = "",
    val meta: SubscriptionMeta = SubscriptionMeta(),
    val warnings: List<String> = emptyList(),
    val outbounds: List<SubscriptionOutbound> = emptyList(),
)

/**
 * Persisted subscription snapshot plus the current server choice.
 *
 * [url] is a secret (it carries the provider token): never log or display it
 * unmasked. [storageError] is set when the saved snapshot cannot be read
 * (undecryptable, corrupt file); the rest of the state is then empty.
 */
data class SubscriptionState(
    val url: String? = null,
    val loaded: LoadedSubscription? = null,
    val updatedAt: Long? = null,
    val selectedTag: String? = null,
    val storageError: Boolean = false,
    /** Persisted allowance; falls back to the snapshot's meta when absent. */
    val traffic: SubscriptionTraffic? = null,
    /**
     * When the next background refresh is due (epoch millis), or `null`
     * when no schedule was persisted yet (older saved snapshot).
     */
    val nextRefreshAtMillis: Long? = null,
    /** Consecutive failed background refreshes; drives exponential backoff. */
    val refreshFailures: Int = 0,
    /**
     * Id of the subscription that owns the selected server. Set on states
     * projected from a saved record so a selection resolves to the right
     * server when several subscriptions contain the same [selectedTag].
     * `null` keeps the old tag-only lookup.
     */
    val subscriptionId: String? = null,
) {
    /**
     * Entries that can be addressed and shown; `direct`/`block` have no tag.
     *
     * Cached per state instance: the getter is read from several composables on
     * every frame, and filtering the whole outbound list each time allocated a
     * new list and ran a full pass per read.
     */
    val selectableOutbounds: List<SubscriptionOutbound> by lazy {
        loaded?.outbounds.orEmpty()
            .filter { it.tag.isNotEmpty() }
            .map { outbound ->
                if (subscriptionId != null && outbound.subscriptionId == null) {
                    outbound.copy(subscriptionId = subscriptionId)
                } else {
                    outbound
                }
            }
    }

    /** The selected server, or `null` when nothing (valid) is selected. */
    val selected: SubscriptionOutbound? by lazy {
        val byTag = selectableOutbounds.filter { it.tag == selectedTag }
        byTag.firstOrNull { it.subscriptionId == subscriptionId } ?: byTag.firstOrNull()
    }

    fun withSelection(tag: String?): SubscriptionState = copy(selectedTag = tag)

    /** Whether [outbound] is the selected server of this state. */
    fun isSelected(outbound: SubscriptionOutbound): Boolean =
        outbound.tag == selectedTag &&
            (subscriptionId == null || outbound.subscriptionId == subscriptionId)
}

/**
 * One saved subscription of the multi-subscription store: the cached document
 * ([url], [loaded], [updatedAt]) plus its own server choice, allowance and
 * background-refresh schedule.
 *
 * [id] is stable for the lifetime of the record and is bound into the
 * ciphertext of the stored blob, so one record's blob cannot be replayed as
 * another's.
 */
data class SubscriptionRecord(
    val id: String,
    val url: String? = null,
    val loaded: LoadedSubscription? = null,
    val updatedAt: Long? = null,
    val selectedTag: String? = null,
    val traffic: SubscriptionTraffic? = null,
    val nextRefreshAtMillis: Long? = null,
    val refreshFailures: Int = 0,
    /**
     * Whether this subscription takes part in the shared server list, quick
     * picker, auto selection and connect. A disabled record keeps its card,
     * title, traffic and settings; only its servers are left out.
     */
    val enabled: Boolean = true,
) {
    /** Provider title from `meta.title`, trimmed; `null` when missing or blank. */
    val title: String?
        get() = loaded?.meta?.title?.trim()?.takeIf { it.isNotEmpty() }

    /** Entries that can be addressed and shown; cached like [SubscriptionState]. */
    val selectableOutbounds: List<SubscriptionOutbound> by lazy {
        loaded?.outbounds.orEmpty().filter { it.tag.isNotEmpty() }
    }

    /** The selected server, or `null` when nothing (valid) is selected. */
    val selected: SubscriptionOutbound? by lazy {
        selectableOutbounds.firstOrNull { it.tag == selectedTag }
    }

    val serverCount: Int get() = selectableOutbounds.size

    fun withSelection(tag: String?): SubscriptionRecord = copy(selectedTag = tag)

    /** Projection for the single-subscription consumers of [SubscriptionState]. */
    fun toSubscriptionState(storageError: Boolean = false): SubscriptionState =
        SubscriptionState(
            url = url,
            loaded = loaded,
            updatedAt = updatedAt,
            selectedTag = selectedTag,
            storageError = storageError,
            traffic = traffic ?: loaded?.meta?.userinfo?.toTraffic(),
            nextRefreshAtMillis = nextRefreshAtMillis,
            refreshFailures = refreshFailures,
            subscriptionId = id,
        )
}

/** All saved subscriptions plus which one is active. */
data class SubscriptionsState(
    val records: List<SubscriptionRecord> = emptyList(),
    val activeId: String? = null,
    val storageError: Boolean = false,
) {
    /** The active record; falls back to the first one when [activeId] is stale. */
    val active: SubscriptionRecord?
        get() = records.firstOrNull { it.id == activeId } ?: records.firstOrNull()

    /** Records whose servers are shared with the connect paths. */
    val enabledRecords: List<SubscriptionRecord> by lazy {
        records.filter { it.enabled }
    }

    /** True when every saved subscription is enabled (and there is one). */
    val allEnabled: Boolean by lazy {
        records.isNotEmpty() && enabledRecords.size == records.size
    }

    /** True when at least one subscription contributes servers. */
    val hasEnabled: Boolean get() = enabledRecords.isNotEmpty()

    /**
     * Servers of every enabled subscription in display order, each carrying
     * its [SubscriptionOutbound.subscriptionId] so equal tags stay distinct.
     */
    val enabledOutbounds: List<SubscriptionOutbound> by lazy {
        enabledRecords.flatMap { record ->
            record.selectableOutbounds.map { outbound ->
                if (outbound.subscriptionId == null) {
                    outbound.copy(subscriptionId = record.id)
                } else {
                    outbound
                }
            }
        }
    }

    /**
     * One [SubscriptionState] over every enabled subscription, for the
     * consumers that were written for a single one (server list, auto
     * selector, VPN session, widget).
     *
     * The active record (or the first enabled one when the active is
     * disabled/stale) is the focus: its title, traffic, schedule and URL are
     * the projection's own. Its selected server is the selection; when it has
     * none, the first enabled record with a selection supplies it. Empty when
     * every subscription is disabled, so callers naturally show the empty
     * state and never connect to a disabled one.
     */
    val combined: SubscriptionState by lazy {
        val enabled = enabledRecords
        if (enabled.isEmpty()) return@lazy SubscriptionState(storageError = storageError)
        val focus = enabled.firstOrNull { it.id == activeId } ?: enabled.first()
        val ordered = listOf(focus) + enabled.filter { it.id != focus.id }
        val selectionOwner = ordered.firstOrNull { it.selectedTag != null }
        val loaded = if (enabled.any { it.loaded != null }) {
            LoadedSubscription(
                identity = focus.loaded?.identity.orEmpty(),
                meta = focus.loaded?.meta ?: SubscriptionMeta(),
                warnings = enabled.flatMap { it.loaded?.warnings.orEmpty() },
                outbounds = enabledOutbounds,
            )
        } else {
            null
        }
        SubscriptionState(
            url = focus.url,
            loaded = loaded,
            updatedAt = focus.updatedAt,
            selectedTag = selectionOwner?.selectedTag ?: focus.selectedTag,
            storageError = storageError,
            traffic = focus.traffic ?: focus.loaded?.meta?.userinfo?.toTraffic(),
            nextRefreshAtMillis = focus.nextRefreshAtMillis,
            refreshFailures = focus.refreshFailures,
            subscriptionId = selectionOwner?.id ?: focus.id,
        )
    }

    val isEmpty: Boolean get() = records.isEmpty()

    /**
     * Projection of the active subscription for the old single-state readers.
     * Prefer [combined] for anything that should see every enabled one.
     */
    val subscription: SubscriptionState
        get() = active?.toSubscriptionState(storageError)
            ?: SubscriptionState(storageError = storageError)
}

/** Outcome of saving one subscription; [id] is `null` on failure. */
data class SubscriptionSaveResult(
    val id: String?,
    val error: SubscriptionError?,
)

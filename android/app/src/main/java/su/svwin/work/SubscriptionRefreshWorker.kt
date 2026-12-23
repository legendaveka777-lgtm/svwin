package su.svwin.work

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import su.svwin.data.AndroidId
import su.svwin.data.SettingsRepository
import su.svwin.data.SubscriptionIdentity
import su.svwin.data.SubscriptionLoadResult
import su.svwin.data.SubscriptionRecord
import su.svwin.data.SubscriptionRefreshPolicy
import su.svwin.data.SubscriptionRepository
import su.svwin.data.SubscriptionUrl
import su.svwin.data.SubscriptionsState

/**
 * Background subscription refresh, driven by [SubscriptionRefreshPolicy].
 *
 * Every saved record with a remote URL whose own schedule is due is refreshed,
 * one after another. The scheduled run waits for a network *and* charging (the
 * usual overnight window); a run triggered by the network coming back only
 * waits for the network. Either way the work happens here, off the UI thread:
 * [SubscriptionRepository.load] already runs the blocking JNI fetch on
 * `Dispatchers.IO`, and this worker only touches DataStore. The active
 * subscription is never changed by a refresh: [SubscriptionRepository.save] is
 * called with `existingId` and `makeActive = false`, so the selection, the
 * allowance and the HWID settings of each record are preserved.
 *
 * Failure handling is ours, not WorkManager's: the worker returns success
 * after persisting each record's next due time itself (exponential backoff,
 * 1 min → 24 h), so the persisted schedules — not a framework retry — are the
 * single source of truth across process restarts. Logs carry only a failure
 * category and a server count, never the URL or a token.
 */
class SubscriptionRefreshWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val repository = SubscriptionRepository(applicationContext)
        val subscriptions = repository.subscriptions.first()
        val now = System.currentTimeMillis()
        val due = SubscriptionRefreshPolicy
            .dueRecords(subscriptions.records, now, hasNetwork())
            .filter(::isRefreshable)
        if (due.isEmpty()) {
            enqueueNext(repository, now)
            return Result.success()
        }

        val settings = SettingsRepository(applicationContext).settings.first()
        val identityJson = SubscriptionIdentity.build(
            settings,
            AndroidId.read(applicationContext),
            SubscriptionIdentity.Device.from(applicationContext),
        )
        if (identityJson == null) {
            Log.w(TAG, "subscription refresh skipped: identity unavailable")
            due.forEach { recordFailure(repository, it, now) }
            enqueueNext(repository, now)
            return Result.success()
        }

        for (record in due) {
            val url = record.url ?: continue
            when (val result = repository.load(url, identityJson)) {
                is SubscriptionLoadResult.Success -> {
                    // A successful save resets this record's schedule (failures
                    // = 0, next due one jittered interval out) in the same edit.
                    val saved = repository.save(
                        url,
                        result.subscription,
                        result.rawJson,
                        existingId = record.id,
                        makeActive = false,
                    )
                    if (saved.error != null) {
                        Log.w(TAG, "subscription refresh could not be stored")
                        recordFailure(repository, record, now)
                    } else {
                        Log.i(
                            TAG,
                            "subscription refreshed: ${result.subscription.outbounds.size} servers",
                        )
                    }
                }
                is SubscriptionLoadResult.Failure -> {
                    Log.w(TAG, "subscription refresh failed: ${result.error.javaClass.simpleName}")
                    recordFailure(repository, record, now)
                }
            }
        }
        enqueueNext(repository, now)
        return Result.success()
    }

    /** Persists the backoff schedule for one more consecutive failure. */
    private suspend fun recordFailure(
        repository: SubscriptionRepository,
        record: SubscriptionRecord,
        nowMillis: Long,
    ) {
        val failures = record.refreshFailures + 1
        val next = SubscriptionRefreshPolicy.nextAfterFailure(nowMillis, failures)
        repository.saveRefreshSchedule(record.id, next, failures)
        Log.w(
            TAG,
            "subscription refresh retry in " +
                "${SubscriptionRefreshPolicy.backoffMillis(failures) / 1000}s (failure $failures)",
        )
    }

    /** Arms the next run from the earliest persisted (or derived) due time. */
    private suspend fun enqueueNext(repository: SubscriptionRepository, nowMillis: Long) {
        val earliest = earliestDue(repository.subscriptions.first()) ?: return
        if (earliest <= nowMillis) {
            SubscriptionRefresher.enqueueImmediate(applicationContext)
        } else {
            SubscriptionRefresher.enqueueScheduled(applicationContext, earliest, nowMillis)
        }
    }

    private fun hasNetwork(): Boolean {
        val manager = applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private companion object {
        const val TAG = "SubscriptionRefresh"
    }
}

/** A record is refreshable when it was fetched from a remote URL. */
private fun isRefreshable(record: SubscriptionRecord): Boolean {
    val url = record.url ?: return false
    return SubscriptionUrl.isRemote(url)
}

/** Earliest due time across all refreshable records, `null` when none has one. */
private fun earliestDue(subscriptions: SubscriptionsState): Long? = subscriptions
    .records
    .filter(::isRefreshable)
    .mapNotNull { SubscriptionRefreshPolicy.effectiveNextDue(it) }
    .minOrNull()

/** Scheduling glue for [SubscriptionRefreshWorker]: one unique work item. */
object SubscriptionRefresher {

    const val UNIQUE_WORK_NAME = "subscription-refresh"

    /**
     * Arms the schedule from the persisted records (called on process start).
     *
     * A record saved before schedules existed gets one computed from its fetch
     * time. An overdue refresh enqueues an immediate network-only run; a future
     * one enqueues the charging-constrained run at its due time.
     */
    suspend fun ensureScheduled(context: Context) {
        val repository = SubscriptionRepository(context.applicationContext)
        val subscriptions = repository.subscriptions.first()
        val now = System.currentTimeMillis()
        val dueTimes = subscriptions.records.filter(::isRefreshable).mapNotNull { record ->
            val effective = SubscriptionRefreshPolicy.effectiveNextDue(record)
            if (record.nextRefreshAtMillis == null && effective != null) {
                repository.saveRefreshSchedule(record.id, effective, record.refreshFailures)
            }
            effective
        }
        val earliest = dueTimes.minOrNull() ?: return
        if (earliest <= now) {
            enqueueImmediate(context)
        } else {
            enqueueScheduled(context, earliest, now)
        }
    }

    /**
     * Network came back: if any record is due (typically one deferred while
     * offline), run now without the charging constraint. A network change
     * alone never forces an early refresh.
     */
    suspend fun refreshIfDueOnNetworkAvailable(context: Context) {
        val subscriptions = SubscriptionRepository(context.applicationContext).subscriptions.first()
        val now = System.currentTimeMillis()
        val due = subscriptions.records.filter(::isRefreshable).any {
            SubscriptionRefreshPolicy.isDue(it, now, hasNetwork = true)
        }
        if (due) enqueueImmediate(context)
    }

    /**
     * Watches the default network and, on every `onAvailable`, checks the
     * schedule off the UI thread. Registration failures are logged and
     * ignored: the scheduled (charging) work still covers the refresh.
     */
    fun registerNetworkCallback(context: Context, scope: CoroutineScope) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val appContext = context.applicationContext
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                scope.launch {
                    runCatching { refreshIfDueOnNetworkAvailable(appContext) }
                        .onFailure { Log.w(TAG, "network-triggered refresh check failed") }
                }
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
        } catch (error: RuntimeException) {
            Log.w(TAG, "network callback registration failed")
        }
    }

    /** Enqueues the charging-constrained run at [nextDueMillis]. */
    internal fun enqueueScheduled(context: Context, nextDueMillis: Long, nowMillis: Long) {
        val delay = (nextDueMillis - nowMillis).coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<SubscriptionRefreshWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresCharging(true)
                    .build(),
            )
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    /** Enqueues an immediate run that only waits for a network. */
    internal fun enqueueImmediate(context: Context) {
        val request = OneTimeWorkRequestBuilder<SubscriptionRefreshWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    private const val TAG = "SubscriptionRefresh"
}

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
import su.svwin.data.SubscriptionRefreshPolicy
import su.svwin.data.SubscriptionRepository
import su.svwin.data.SubscriptionState
import su.svwin.data.SubscriptionUrl

/**
 * Background subscription refresh, driven by [SubscriptionRefreshPolicy].
 *
 * The scheduled run waits for a network *and* charging (the usual overnight
 * window); a run triggered by the network coming back only waits for the
 * network. Either way the work happens here, off the UI thread:
 * [SubscriptionRepository.load] already runs the blocking JNI fetch on
 * `Dispatchers.IO`, and this worker only touches DataStore — a running
 * tunnel is never restarted, the refreshed snapshot applies at the next
 * connection, and the selected server / HWID settings / traffic budget are
 * preserved by [SubscriptionRepository.save].
 *
 * Failure handling is ours, not WorkManager's: the worker returns success
 * after persisting the next due time itself (exponential backoff,
 * 1 min → 24 h), so the persisted schedule — not a framework retry — is
 * the single source of truth across process restarts. Logs carry only a
 * failure category and a server count, never the URL or a token.
 */
class SubscriptionRefreshWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val repository = SubscriptionRepository(applicationContext)
        val state = repository.state.first()
        val url = state.url
        if (url == null || !SubscriptionUrl.isRemote(url)) {
            // Nothing fetchable saved (offline share-link source or none):
            // a later save re-arms the schedule via SvWinApplication.
            return Result.success()
        }
        val now = System.currentTimeMillis()
        if (!SubscriptionRefreshPolicy.isDue(state, now, hasNetwork = hasNetwork())) {
            SubscriptionRefresher.enqueueScheduled(applicationContext, state, now)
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
            recordFailure(repository, state, now)
            return Result.success()
        }

        return when (val result = repository.load(url, identityJson)) {
            is SubscriptionLoadResult.Success -> {
                val saveError = repository.save(url, result.subscription, result.rawJson)
                if (saveError != null) {
                    Log.w(TAG, "subscription refresh could not be stored")
                    recordFailure(repository, state, now)
                } else {
                    // save() already reset the schedule (failures = 0, next
                    // due one jittered interval out) in the same atomic edit.
                    val fresh = repository.state.first()
                    SubscriptionRefresher.enqueueScheduled(applicationContext, fresh, now)
                    Log.i(
                        TAG,
                        "subscription refreshed: ${result.subscription.outbounds.size} servers",
                    )
                }
                Result.success()
            }
            is SubscriptionLoadResult.Failure -> {
                Log.w(TAG, "subscription refresh failed: ${result.error.javaClass.simpleName}")
                recordFailure(repository, state, now)
                Result.success()
            }
        }
    }

    /** Persists the backoff schedule for one more consecutive failure. */
    private suspend fun recordFailure(
        repository: SubscriptionRepository,
        state: SubscriptionState,
        nowMillis: Long,
    ) {
        val failures = state.refreshFailures + 1
        val next = SubscriptionRefreshPolicy.nextAfterFailure(nowMillis, failures)
        repository.saveRefreshSchedule(next, failures)
        SubscriptionRefresher.enqueueScheduled(applicationContext, state.copy(nextRefreshAtMillis = next), nowMillis)
        Log.w(TAG, "subscription refresh retry in ${SubscriptionRefreshPolicy.backoffMillis(failures) / 1000}s (failure $failures)")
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

/** Scheduling glue for [SubscriptionRefreshWorker]: one unique work item. */
object SubscriptionRefresher {

    const val UNIQUE_WORK_NAME = "subscription-refresh"

    /**
     * Arms the schedule from the persisted state (called on process start).
     *
     * An overdue refresh enqueues an immediate network-only run; a future
     * one enqueues the charging-constrained run at its due time. A snapshot
     * saved before schedules existed gets one computed from its fetch time.
     */
    suspend fun ensureScheduled(context: Context) {
        val repository = SubscriptionRepository(context.applicationContext)
        val state = repository.state.first()
        if (!isRefreshable(state)) return
        val now = System.currentTimeMillis()
        val effective = effectiveNextDue(state) ?: return
        if (state.nextRefreshAtMillis == null) {
            repository.saveRefreshSchedule(effective, state.refreshFailures)
        }
        if (effective <= now) {
            enqueueImmediate(context)
        } else {
            enqueueScheduled(context, state.copy(nextRefreshAtMillis = effective), now)
        }
    }

    /**
     * Network came back: if a refresh is due (typically one deferred while
     * offline), run it now without the charging constraint. A network
     * change alone never forces an early refresh.
     */
    suspend fun refreshIfDueOnNetworkAvailable(context: Context) {
        val state = SubscriptionRepository(context.applicationContext).state.first()
        if (!isRefreshable(state)) return
        val now = System.currentTimeMillis()
        if (SubscriptionRefreshPolicy.isDue(state, now, hasNetwork = true)) {
            enqueueImmediate(context)
        }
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

    /** Enqueues the charging-constrained run at the state's due time. */
    internal fun enqueueScheduled(context: Context, state: SubscriptionState, nowMillis: Long) {
        val next = effectiveNextDue(state) ?: return
        val delay = (next - nowMillis).coerceAtLeast(0)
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

    private fun isRefreshable(state: SubscriptionState): Boolean {
        val url = state.url ?: return false
        return SubscriptionUrl.isRemote(url)
    }

    /** Persisted due time, or one derived from the last fetch (older snapshots). */
    private fun effectiveNextDue(state: SubscriptionState): Long? {
        state.nextRefreshAtMillis?.let { return it }
        val updatedAt = state.updatedAt ?: return null
        return SubscriptionRefreshPolicy.nextAfterSuccess(
            nowMillis = updatedAt,
            updateIntervalHours = state.loaded?.meta?.updateIntervalHours,
            jitterFraction = SubscriptionRefreshPolicy.randomJitterFraction(),
        )
    }

    private const val TAG = "SubscriptionRefresh"
}

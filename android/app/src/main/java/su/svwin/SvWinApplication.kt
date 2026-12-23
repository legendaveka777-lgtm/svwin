package su.svwin

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import androidx.glance.appwidget.updateAll
import su.svwin.data.AppSettings
import su.svwin.data.SettingsRepository
import su.svwin.data.SubscriptionRepository
import su.svwin.data.SubscriptionState
import su.svwin.data.SubscriptionsState
import su.svwin.ui.connect.AutoServerSelector
import su.svwin.ui.connect.BanditStateStore
import su.svwin.ui.connect.NativeAutoBandit
import su.svwin.ui.connect.ProbeAutoServerPicker
import su.svwin.vpn.AutoSelector
import su.svwin.vpn.VpnState
import su.svwin.work.SubscriptionRefresher
import su.svwin.widget.SvWinWidget
import su.svwin.widget.WidgetViewState
import su.svwin.widget.widgetServerName

/**
 * Process-wide glue for the home-screen widget.
 *
 * Glance widgets are only redrawn when something asks for it. The VPN state
 * and the selected server are the only inputs of the widget, so they are
 * observed here and the widget is updated on an actual change - never on a
 * timer ([WidgetViewState] equality drops health-only updates).
 */
class SvWinApplication : Application() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * One repository per process. Screens used to construct their own
     * repository, so the same subscription snapshot was decrypted, parsed and
     * kept in memory once per ViewModel (plus once for the widget).
     */
    val settingsRepository: SettingsRepository by lazy { SettingsRepository(this) }
    val subscriptionRepository: SubscriptionRepository by lazy { SubscriptionRepository(this) }

    /**
     * Bandit of the process: the auto selector learns from its probes and the
     * failover orders its plan with the same posterior (and persists it in
     * the same store), so a server that failed while connected is not
     * preferred on the next attempt.
     */
    val autoBandit by lazy { NativeAutoBandit(BanditStateStore(this)) }

    /**
     * Shared parsed state, collected once. `Eagerly` is deliberate: the
     * widget observer below subscribes for the whole process lifetime
     * anyway, so a lazy start would only add re-parsing on screen changes.
     */
    val settings: StateFlow<AppSettings> by lazy {
        settingsRepository.settings.stateIn(scope, SharingStarted.Eagerly, AppSettings())
    }

    /**
     * Every saved subscription with its own selection and schedule. Screens
     * that manage several subscriptions read this; [subscription] stays the
     * active-subscription projection for the single-state consumers.
     */
    val subscriptions: StateFlow<SubscriptionsState> by lazy {
        subscriptionRepository.subscriptions
            .stateIn(scope, SharingStarted.Eagerly, SubscriptionsState())
    }
    val subscription: StateFlow<SubscriptionState> by lazy {
        subscriptions
            .map { it.subscription }
            .stateIn(scope, SharingStarted.Eagerly, SubscriptionState())
    }

    override fun onCreate() {
        super.onCreate()
        // Full auto mode is shared by the Connect screen, the Quick Settings
        // tile and the widget: the probe pipeline is installed once per
        // process and VpnSession runs it for every connect path.
        AutoSelector.install(
            ProbeAutoServerPicker(
                AutoServerSelector(bandit = autoBandit),
            ),
        )
        // Background subscription refresh: arm the persisted schedule and
        // refresh overdue snapshots when the network (re)appears. Both run
        // off the UI thread and only enqueue WorkManager work — the JNI
        // fetch itself happens in the worker on Dispatchers.IO.
        scope.launch {
            try {
                SubscriptionRefresher.ensureScheduled(this@SvWinApplication)
            } catch (error: Exception) {
                // No schedule armed this launch; the next one retries.
            }
        }
        SubscriptionRefresher.registerNetworkCallback(this, scope)
        scope.launch {
            widgetStates()
                .collect {
                    // A failed redraw must not stop future updates.
                    runCatching { SvWinWidget().updateAll(this@SvWinApplication) }
                }
        }
    }

    private fun widgetStates(): Flow<WidgetViewState> {
        val selectedServer = subscription
            .map { state ->
                state.selected?.let { outbound ->
                    outbound.name?.takeIf { it.isNotBlank() } ?: outbound.tag
                }
            }
            .distinctUntilChanged()
        return combine(
            VpnState.status,
            VpnState.health,
            VpnState.error,
            selectedServer,
        ) { status, health, error, selected ->
            WidgetViewState(
                status = status,
                server = widgetServerName(status, health.serverName, selected),
                error = error,
            )
        }.distinctUntilChanged()
    }
}

/**
 * The process-wide stores. Every component of the app runs in the default
 * process, so the Application is always [SvWinApplication].
 */
val Context.svwinApp: SvWinApplication
    get() = applicationContext as SvWinApplication

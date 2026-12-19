package su.svwin.ui.stats

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import su.svwin.core.NativeCore
import su.svwin.ui.connect.StatsParseResult
import su.svwin.ui.connect.StatsParser
import su.svwin.ui.connect.TrafficMeter
import su.svwin.vpn.VpnState
import su.svwin.vpn.VpnStatus

/** Everything the Traffic screen renders, refreshed at most once per second. */
data class TrafficUiState(
    val connected: Boolean = false,
    val serverName: String? = null,
    val uptimeMs: Long = 0L,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val rxBytesPerSecond: Double = 0.0,
    val txBytesPerSecond: Double = 0.0,
    val samples: SpeedHistorySnapshot = SpeedHistorySnapshot(),
    val error: String? = null,
) {
    val totalBytes: Long
        get() = if (rxBytes > Long.MAX_VALUE - txBytes) Long.MAX_VALUE else rxBytes + txBytes
}

/** Immutable copy of the sparkline window. */
data class SpeedHistorySnapshot(
    val rx: List<Float> = emptyList(),
    val tx: List<Float> = emptyList(),
)

/**
 * Collects the tunnel counters into a [StateFlow] while the Traffic screen is
 * visible. [start] is idempotent; [stop] cancels the 1 Hz collection and is
 * called from `onDispose`, so no coroutine survives the screen.
 */
class TrafficStatsViewModel(application: Application) : AndroidViewModel(application) {

    private val meter = TrafficMeter()
    private val history = SpeedHistory()
    private var lastStatsAt = 0L
    private var pollJob: Job? = null

    private val _state = MutableStateFlow(TrafficUiState())
    val state: StateFlow<TrafficUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            VpnState.status.collect { status ->
                if (status != VpnStatus.CONNECTED) reset()
            }
        }
        viewModelScope.launch {
            VpnState.health.collect { health ->
                _state.update { it.copy(serverName = health.serverName ?: health.serverTag) }
            }
        }
    }

    fun start() {
        if (pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                sample()
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun sample() {
        val connected = VpnState.status.value == VpnStatus.CONNECTED
        val handle = VpnState.handle.value
        if (!connected || handle == 0L) {
            if (_state.value.connected) reset()
            return
        }
        val result = withContext(Dispatchers.IO) {
            try {
                StatsParser.parse(NativeCore.stats(handle))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: RuntimeException) {
                StatsParseResult.Invalid(error.message ?: "stats call failed")
            } catch (error: LinkageError) {
                StatsParseResult.Invalid(error.message ?: "native core unavailable")
            }
        }
        when (result) {
            is StatsParseResult.Parsed -> {
                val stats = result.stats
                val now = SystemClock.elapsedRealtime()
                val elapsed = if (lastStatsAt == 0L) 0L else now - lastStatsAt
                lastStatsAt = now
                val speed = meter.update(stats.rxBytes, stats.txBytes, elapsed)
                history.add(SpeedSample(speed.rxBytesPerSecond, speed.txBytesPerSecond))
                val (rx, tx) = history.normalized()
                _state.update {
                    it.copy(
                        connected = true,
                        uptimeMs = stats.uptimeMs,
                        rxBytes = stats.rxBytes,
                        txBytes = stats.txBytes,
                        rxBytesPerSecond = speed.rxBytesPerSecond,
                        txBytesPerSecond = speed.txBytesPerSecond,
                        samples = SpeedHistorySnapshot(rx = rx, tx = tx),
                        error = null,
                    )
                }
            }

            is StatsParseResult.Invalid -> _state.update { it.copy(error = result.reason) }
        }
    }

    private fun reset() {
        meter.reset()
        history.clear()
        lastStatsAt = 0L
        _state.update {
            TrafficUiState(serverName = it.serverName)
        }
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }

    private companion object {
        const val POLL_INTERVAL_MS = 1_000L
    }
}

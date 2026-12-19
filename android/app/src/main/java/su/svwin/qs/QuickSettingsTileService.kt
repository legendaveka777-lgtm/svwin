package su.svwin.qs

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import su.svwin.MainActivity
import su.svwin.R
import su.svwin.vpn.TILE_VPN_CONSENT_EXTRA
import su.svwin.vpn.TileClick
import su.svwin.vpn.VpnSession
import su.svwin.vpn.VpnState
import su.svwin.vpn.tileClick
import su.svwin.vpn.tileVisual

/**
 * Quick Settings tile: shows the tunnel state and toggles it.
 *
 * A tap starts or stops the tunnel (a pending attempt is cancelled by the same
 * tap), the first tap without VPN consent opens the system consent dialog, and
 * a long press opens the app. The tile follows [VpnState], the single source
 * of truth owned by the VPN service.
 */
class QuickSettingsTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listening: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        listening = scope.launch {
            VpnState.status.collect { render() }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        render()
    }

    override fun onClick() {
        super.onClick()
        val needsPermission = VpnService.prepare(this) != null
        when (tileClick(VpnState.status.value, needsPermission)) {
            TileClick.DISCONNECT -> VpnSession.disconnect(this)
            TileClick.REQUEST_PERMISSION -> requestVpnPermission()
            // Auto mode probes for seconds; the tile binding is torn down as
            // soon as the shade collapses, so the start must not live in the
            // tile's own scope. A later disconnect still cancels it through
            // the attempt generation in VpnSession.
            TileClick.CONNECT ->
                connectScope.launch { VpnSession.connect(this@QuickSettingsTileService) }
        }
    }

    private fun render() {
        val tile = qsTile ?: return
        val visual = tileVisual(VpnState.status.value)
        tile.state = if (visual.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(this, visual.icon)
        tile.label = getString(R.string.app_name)
        val subtitle = getString(visual.subtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        tile.contentDescription = getString(R.string.qs_tile_content_description, subtitle)
        tile.updateTile()
    }

    private fun requestVpnPermission() {
        // Do not launch the system consent dialog (VpnService.prepare)
        // directly from the tile: started through startActivityAndCollapse
        // its activity is created (START result=0) but never becomes visible
        // or resumed — the shade collapses onto the previous top activity and
        // the user sees nothing happen (reproduced on Android 16:
        // topResumedActivity stays the app/launcher, vpndialogs freezes in
        // the background). Route through MainActivity instead, which runs
        // the same prepare intent from its ActivityResultLauncher (the path
        // the Connect screen uses, and the dialog does show there) and
        // connects after consent, like the tap asked for. The widget
        // already opens the app this way when consent is missing.
        val intent = Intent(this, MainActivity::class.java)
            .putExtra(TILE_VPN_CONSENT_EXTRA, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityAndCollapseCompat(intent)
    }

    /** API 34 requires the PendingIntent variant of startActivityAndCollapse. */
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startActivityAndCollapseCompat(intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private companion object {
        /**
         * Process-wide scope for starts from the tile: they must survive
         * [onDestroy] of the tile binding, otherwise the auto-mode probe is
         * cancelled the moment the shade closes.
         */
        val connectScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

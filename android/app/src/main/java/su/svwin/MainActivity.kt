package su.svwin

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import su.svwin.core.NativeCore
import su.svwin.data.ImportInbox
import su.svwin.data.ImportPayload
import su.svwin.data.LogLevel
import su.svwin.data.SvwinDeepLink
import su.svwin.diagnostics.DiagnosticsRepository
import su.svwin.ui.AppLocale
import su.svwin.ui.SvWinApp
import su.svwin.ui.settings.SettingsViewModel
import su.svwin.ui.theme.SvWinTheme
import su.svwin.vpn.TILE_VPN_CONSENT_EXTRA
import su.svwin.vpn.TileConsentAction
import su.svwin.vpn.VpnSession
import su.svwin.vpn.tileConsentAction

class MainActivity : ComponentActivity() {

    /**
     * VPN consent requested on behalf of the Quick Settings tile. The tile
     * routes through this activity because the consent dialog launched from
     * the tile itself never becomes visible (see QuickSettingsTileService);
     * this launcher is the same path the Connect screen uses. Consent
     * completes the connect the tile tap asked for, through the shared
     * [VpnSession] entry point (auto-selection included).
     */
    private val vpnConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                lifecycleScope.launch { VpnSession.connect(applicationContext) }
            }
        }
    /** Applies the language from Settings before any resource is resolved. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only a fresh start: a recreated activity (rotation) still holds the
        // original intent, and re-offering it would reopen the dialog.
        if (savedInstanceState == null) {
            handleImportIntent(intent)
            handleTileConsentIntent(intent)
        }
        // Cold start: loading the JNI library and initializing the platform
        // TLS verifier are only needed before the first native TLS call, not
        // before the first frame. Run them on IO so the .so relocation and the
        // trust-store setup do not block the first composition; later native
        // calls wait on the class initialization if this has not finished.
        lifecycleScope.launch(Dispatchers.IO) {
            DiagnosticsRepository.recordEnvironment()
            try {
                NativeCore.initPlatformTls(applicationContext)
            } catch (error: LinkageError) {
                // No .so for this ABI: native features report "unavailable"
                // when they are used instead of crashing the start-up.
                DiagnosticsRepository.record(
                    "app",
                    "native TLS unavailable: ${error.javaClass.simpleName}",
                    level = LogLevel.WARN,
                )
            } catch (error: RuntimeException) {
                // The native guard converts verifier failures into a
                // RuntimeException; an uncaught one here would crash the
                // cold start on the IO dispatcher.
                DiagnosticsRepository.record(
                    "app",
                    "native TLS init failed: ${error.message ?: error.javaClass.simpleName}",
                    level = LogLevel.WARN,
                )
            }
        }
        enableEdgeToEdge()
        setContent {
            val settingsViewModel: SettingsViewModel = viewModel()
            val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
            SvWinTheme(
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor,
            ) {
                SvWinApp(settingsViewModel = settingsViewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleImportIntent(intent)
        handleTileConsentIntent(intent)
    }

    /**
     * Completes a tile tap that arrived without VPN consent: shows the
     * system consent dialog from this activity (where it is visible) and
     * connects through [VpnSession] once granted. Without the tile extra
     * this is a no-op, so ordinary launches and deep links are unaffected —
     * a link alone still never starts a connection.
     */
    private fun handleTileConsentIntent(intent: Intent?) {
        val prepareIntent = VpnService.prepare(this)
        val action = tileConsentAction(
            extraPresent = intent?.hasExtra(TILE_VPN_CONSENT_EXTRA) == true,
            prepareNeeded = prepareIntent != null,
        )
        when (action) {
            TileConsentAction.NONE -> Unit
            TileConsentAction.REQUEST_PERMISSION ->
                prepareIntent?.let(vpnConsentLauncher::launch)
            TileConsentAction.CONNECT_NOW ->
                lifecycleScope.launch { VpnSession.connect(applicationContext) }
        }
    }

    /**
     * Routes a VIEW/SEND intent into [ImportInbox].
     *
     * Only known share schemes and `svwin://import?url=` are accepted, and
     * nothing is loaded here: the Servers screen opens a confirmation dialog
     * with the payload, so a link cannot start a connection on its own.
     */
    private fun handleImportIntent(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data?.let(::viewPayload)
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }?.trim().takeUnless { it.isNullOrEmpty() } ?: return
        when (ImportPayload.parse(text)) {
            is ImportPayload.SubscriptionUrls, is ImportPayload.ShareLinks ->
                ImportInbox.offer(text)

            else -> DiagnosticsRepository.record(
                "deep link",
                "ignored unsupported import payload",
                level = LogLevel.WARN,
            )
        }
    }

    private fun viewPayload(uri: Uri): String? = when (uri.scheme?.lowercase()) {
        SvwinDeepLink.SCHEME ->
            (SvwinDeepLink.parse(uri.toString()) as? SvwinDeepLink.Result.Import)?.url

        in ImportPayload.SHARE_SCHEMES -> uri.toString()
        else -> null
    }
}

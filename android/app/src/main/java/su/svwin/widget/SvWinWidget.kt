package su.svwin.widget

import android.content.Context
import android.net.VpnService
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.LocalContext
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.color.ColorProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import su.svwin.MainActivity
import su.svwin.R
import su.svwin.SvWinApplication
import su.svwin.data.SubscriptionRepository
import su.svwin.data.SubscriptionState
import su.svwin.vpn.VpnSession
import su.svwin.vpn.VpnState
import su.svwin.vpn.VpnStatus
import su.svwin.vpn.VpnToggle
import su.svwin.vpn.statusColor
import su.svwin.vpn.vpnToggle
import su.svwin.vpn.widgetVisual

/** Everything the widget renders; equality decides when a re-render is needed. */
data class WidgetViewState(
    val status: VpnStatus,
    val server: String?,
    val error: String?,
)

/** Status text, toggle label and server line of the widget. */
class SvWinWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val state = loadState(context)
        provideContent { WidgetContent(context, state) }
    }

    private suspend fun loadState(context: Context): WidgetViewState {
        val selected = selectedServerName(context)
        val health = VpnState.health.value
        return WidgetViewState(
            status = VpnState.status.value,
            server = widgetServerName(VpnState.status.value, health.serverName, selected),
            error = VpnState.error.value,
        )
    }
}

/**
 * Selected server shown by the widget: its display name, else its tag.
 *
 * The widget runs in the app process, so the already parsed process-wide
 * subscription state is enough - it must not decrypt the saved snapshot
 * through the Keystore and re-parse the whole subscription on every redraw.
 * A context without our application (tests, previews) keeps one bounded
 * repository read.
 */
internal suspend fun selectedServerName(context: Context): String? {
    val app = context.applicationContext as? SvWinApplication
    if (app != null) return selectedServerName(app.subscription.value)
    return runCatching {
        withTimeoutOrNull(SERVER_READ_TIMEOUT_MS) {
            selectedServerName(SubscriptionRepository(context).state.first())
        }
    }.getOrNull()
}

/** Display name of the selected server, else its tag; `null` when none. */
internal fun selectedServerName(state: SubscriptionState): String? =
    state.selected?.let { outbound ->
        outbound.name?.takeIf { it.isNotBlank() } ?: outbound.tag
    }

/** Keystore decryption must never keep a widget update pending forever. */
private const val SERVER_READ_TIMEOUT_MS = 3_000L

/** Toggle button of the widget: connect or stop the tunnel, then redraw. */
class ToggleVpnAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters,
    ) {
        when (vpnToggle(VpnState.status.value)) {
            VpnToggle.CONNECT -> VpnSession.connect(context)
            VpnToggle.DISCONNECT -> VpnSession.disconnect(context)
        }
        SvWinWidget().update(context, glanceId)
    }
}

/** Server line: the active server while a tunnel exists, else the selection. */
fun widgetServerName(status: VpnStatus, activeServer: String?, selectedServer: String?): String? =
    when (status) {
        VpnStatus.CONNECTING, VpnStatus.CHECKING, VpnStatus.CONNECTED ->
            activeServer ?: selectedServer
        VpnStatus.DISCONNECTED, VpnStatus.ERROR -> selectedServer
    }

@Composable
private fun WidgetContent(context: Context, state: WidgetViewState) {
    val visual = widgetVisual(state.status)
    val resources = LocalContext.current
    val dayText = Color(0xFF101418)
    val nightText = Color(0xFFF5F7FA)
    val textStyle = TextStyle(
        color = ColorProvider(day = dayText, night = nightText),
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
    )
    val secondaryStyle = TextStyle(
        color = ColorProvider(day = Color(0xFF5F6672), night = Color(0xFFA8AFBA)),
        fontSize = 12.sp,
    )
    // Opening the app is a PendingIntent, so it also works when the process
    // cannot launch activities itself; connecting directly needs VPN consent,
    // which only the app screen can request.
    val toggleAction = if (visual.action == VpnToggle.CONNECT && VpnService.prepare(context) != null) {
        actionStartActivity<MainActivity>()
    } else {
        actionRunCallback<ToggleVpnAction>()
    }
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(ColorProvider(day = Color(0xFFFFFFFF), night = Color(0xFF16181D)))
            .cornerRadius(20.dp)
            .padding(14.dp)
            .clickable(actionStartActivity<MainActivity>()),
    ) {
        Row(verticalAlignment = Alignment.Vertical.CenterVertically) {
            Box(
                modifier = GlanceModifier
                    .size(10.dp)
                    .background(ColorProvider(day = Color(statusColor(state.status)), night = Color(statusColor(state.status))))
                    .cornerRadius(5.dp),
            ) {}
            Spacer(GlanceModifier.width(8.dp))
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(resources.getString(visual.statusText), style = textStyle, maxLines = 1)
                Text(
                    state.server ?: resources.getString(R.string.widget_server_none),
                    style = secondaryStyle,
                    maxLines = 1,
                )
            }
            Spacer(GlanceModifier.width(8.dp))
            Box(
                modifier = GlanceModifier
                    .background(ColorProvider(day = Color(0xFF2F5FE3), night = Color(0xFF8FB0FF)))
                    .cornerRadius(18.dp)
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .clickable(toggleAction),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    resources.getString(visual.actionLabel),
                    style = TextStyle(
                        color = ColorProvider(day = Color(0xFFFFFFFF), night = Color(0xFF0B1220)),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

package su.svwin.ui.servers

import android.annotation.SuppressLint
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import su.svwin.R
import su.svwin.data.OutboundEndpoint
import su.svwin.data.SubscriptionOutbound
import su.svwin.ui.connect.LatencyQuality
import su.svwin.ui.connect.latencyQuality
import su.svwin.ui.theme.LocalSvStatusColors
import su.svwin.ui.theme.SvStatusColors
import su.svwin.ui.theme.tabular

/** Flag emoji of a server, or a neutral pin when no country is recognised. */
@Composable
fun ServerFlag(flag: String?, modifier: Modifier = Modifier) {
    if (flag != null) {
        // Decorative: the server name right next to it already says the
        // country, and TalkBack reads an emoji flag as a second name.
        Text(
            text = flag,
            style = MaterialTheme.typography.titleLarge,
            modifier = modifier.clearAndSetSemantics { },
        )
    } else {
        Icon(
            imageVector = Icons.Filled.Place,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.size(22.dp),
        )
    }
}

/** Small tonal `VLESS`-style protocol label. */
@Composable
fun ProtocolBadge(protocol: String, modifier: Modifier = Modifier) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f),
        modifier = modifier,
    ) {
        Text(
            text = protocol,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/**
 * Colors of the latency chip: the accent dot, the container and the text.
 *
 * Text never sits on a low-alpha tint of its own accent: that put the light
 * theme at ~4.2:1 for every state (the inventory measured 4.48:1 for the red
 * latency, D5). Each state uses an M3 container/content token pair instead.
 */
@Immutable
data class PingChipColors(
    val accent: Color,
    val container: Color,
    val content: Color,
)

/** Pure so the WCAG contrast of every state is checked in a unit test. */
fun pingChipColors(
    state: PingState,
    scheme: ColorScheme,
    status: SvStatusColors,
): PingChipColors = when (state) {
    is PingState.Ok -> when {
        // Only the TCP baseline answered: the latency is not the real path.
        state.realFailure != null -> PingChipColors(
            accent = status.warning,
            container = status.warningContainer,
            content = status.onWarningContainer,
        )

        // The color follows the number shown first (server RTT), not the
        // handshake-inflated tunnel latency.
        else -> when (latencyQuality(state.rttMs)) {
            LatencyQuality.EXCELLENT, LatencyQuality.GOOD -> PingChipColors(
                accent = status.success,
                container = status.successContainer,
                content = status.onSuccessContainer,
            )

            LatencyQuality.MEDIUM -> PingChipColors(
                accent = status.warning,
                container = status.warningContainer,
                content = status.onWarningContainer,
            )

            LatencyQuality.POOR -> PingChipColors(
                accent = scheme.error,
                container = scheme.errorContainer,
                content = scheme.onErrorContainer,
            )

            LatencyQuality.UNKNOWN -> PingChipColors(
                accent = status.neutral,
                container = scheme.surfaceContainerHighest,
                content = scheme.onSurfaceVariant,
            )
        }
    }

    is PingState.Failed -> PingChipColors(
        accent = scheme.error,
        container = scheme.errorContainer,
        content = scheme.onErrorContainer,
    )

    PingState.Unavailable -> PingChipColors(
        accent = status.warning,
        container = status.warningContainer,
        content = status.onWarningContainer,
    )

    PingState.Checking -> PingChipColors(
        accent = scheme.primary,
        container = scheme.primaryContainer,
        content = scheme.onPrimaryContainer,
    )

    PingState.Idle -> PingChipColors(
        accent = status.neutral,
        container = scheme.surfaceContainerHighest,
        content = scheme.onSurfaceVariant,
    )
}

/**
 * Latency chip: text plus a colored dot, so the state never relies on color
 * alone. Width is stable thanks to tabular figures. While a probe is in
 * flight the dot is replaced by a small spinner (D9).
 */
@Composable
fun PingChip(state: PingState, modifier: Modifier = Modifier) {
    val colors = LocalSvStatusColors.current
    val scheme = MaterialTheme.colorScheme
    val chip = pingChipColors(state, scheme, colors)
    val text = when (pingChipLabel(state)) {
        PingChipLabel.REAL -> stringResource(
            R.string.latency_tunnel_value,
            (state as PingState.Ok).ms,
        )

        PingChipLabel.REAL_WITH_TCP -> stringResource(
            R.string.latency_dual_value,
            (state as PingState.Ok).rttMs,
            state.ms,
        )

        PingChipLabel.TCP_ONLY -> stringResource(
            R.string.latency_tcp_value,
            (state as? PingState.Ok)?.ms ?: 0,
        )

        PingChipLabel.TIMEOUT -> stringResource(R.string.ping_timeout)
        PingChipLabel.ERROR -> stringResource(R.string.ping_error)
        PingChipLabel.UNSUPPORTED -> stringResource(R.string.ping_unsupported)
        PingChipLabel.NO_ENDPOINT -> stringResource(R.string.ping_no_endpoint)
        PingChipLabel.UNAVAILABLE -> stringResource(R.string.ping_unavailable_short)
        PingChipLabel.CHECKING -> stringResource(R.string.ping_checking)
        PingChipLabel.IDLE -> stringResource(R.string.latency_unavailable)
    }
    Surface(
        shape = CircleShape,
        color = chip.container,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Fixed 10 dp slot: the spinner is wider than the dot, and the
            // chip must not change width when a probe starts.
            Box(modifier = Modifier.size(10.dp), contentAlignment = Alignment.Center) {
                if (state == PingState.Checking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(10.dp),
                        strokeWidth = 1.dp,
                        color = chip.accent,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .background(chip.accent, CircleShape),
                    )
                }
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.tabular(),
                color = chip.content,
                maxLines = 1,
            )
        }
    }
}

/**
 * Small tonal `whitelist` label for the provider's limited servers (see
 * [su.svwin.data.ServerWhitelist]): they are auto-selected only as the last
 * resort, so the row says why instead of hiding them.
 */
@Composable
fun WhitelistBadge(modifier: Modifier = Modifier) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.75f),
        modifier = modifier,
    ) {
        Text(
            text = stringResource(R.string.server_whitelist_badge),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/** One selectable server card: radio, flag, name, protocol/endpoint and ping. */
@Composable
fun ServerListItem(
    outbound: SubscriptionOutbound,
    selected: Boolean,
    ping: PingState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    speedMbps: Double? = null,
    whitelist: Boolean = false,
) {
    val display = remember(
        outbound.tag,
        outbound.name,
        outbound.protocol,
        outbound.raw?.optString("name"),
    ) { ServerDisplayParser.parse(outbound) }
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    // Spring color/border transition instead of an instant swap: selection is
    // a spatial change and M3 Expressive motion keeps it continuous. The
    // animated values are read only inside drawBehind, so the animation does
    // not recompose the row on every frame.
    val containerColor = animateColorAsState(
        targetValue = if (selected) {
            scheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            scheme.surfaceContainerHigh.copy(alpha = 0.55f)
        },
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "serverCardColor",
    )
    val borderColor = animateColorAsState(
        targetValue = if (selected) scheme.primary.copy(alpha = 0.6f) else Color.Transparent,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "serverCardBorder",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .drawBehind {
                val corner = CornerRadius(20.dp.toPx())
                drawRoundRect(color = containerColor.value, cornerRadius = corner)
                // Always a 1 dp border so the row does not shift when selected.
                drawRoundRect(
                    color = borderColor.value,
                    cornerRadius = corner,
                    style = Stroke(width = 1.dp.toPx()),
                )
            }
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = 10.dp,
                vertical = if (compact) 4.dp else 10.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null)
            ServerFlag(flag = display.flag)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 10.dp),
            ) {
                Text(
                    text = display.name,
                    style = if (compact) {
                        MaterialTheme.typography.bodyLarge
                    } else {
                        MaterialTheme.typography.titleMedium
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (whitelist) WhitelistBadge()
                    ProtocolBadge(protocol = display.protocol)
                    OutboundEndpoint.format(outbound.raw)?.let { endpoint ->
                        Text(
                            text = endpoint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    speedMbps?.let { mbps ->
                        Text(
                            text = stringResource(
                                R.string.server_speed_value,
                                formatSpeedMbps(mbps),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                        )
                    }
                }
            }
            PingChip(state = ping)
        }
    }
}

/**
 * Placement/fade animation of a server row: one spring for reordering (ping
 * sort, filtering) and short fades for rows entering or leaving the list.
 *
 * A [LazyItemScope] extension, not a [Modifier] one: `animateItem` is only
 * meaningful inside a lazy list.
 */
@SuppressLint("ModifierFactoryExtensionFunction")
fun LazyItemScope.animateServerItem(): Modifier = Modifier.animateItem(
    fadeInSpec = tween(durationMillis = 150),
    placementSpec = spring(stiffness = Spring.StiffnessMediumLow),
    fadeOutSpec = tween(durationMillis = 150),
)

/**
 * A server row that owns its ping lookup.
 *
 * [pings] is passed as a [State] and read only inside [derivedStateOf]: a
 * result for another server does not recompose this row, and this row
 * recomposes only when its own chip value actually changes.
 */
@Composable
fun ServerRow(
    outbound: SubscriptionOutbound,
    selected: Boolean,
    pings: State<Map<String, PingState>>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    speeds: State<Map<String, Double>>? = null,
    whitelist: Boolean = false,
) {
    // The identity is formatting plus JSON reads: build it once per server,
    // not once per ping result per row.
    val stableKey = remember(outbound) { pingKey(outbound) }
    val ping by remember(stableKey, outbound.tag, pings) {
        derivedStateOf {
            val current = pings.value
            current[stableKey] ?: current[outbound.tag] ?: PingState.Idle
        }
    }
    val speedMbps by remember(stableKey, outbound.tag, speeds) {
        derivedStateOf {
            val current = speeds?.value
            current?.get(stableKey) ?: current?.get(outbound.tag)
        }
    }
    ServerListItem(
        outbound = outbound,
        selected = selected,
        ping = ping,
        onClick = onClick,
        modifier = modifier,
        compact = compact,
        speedMbps = speedMbps,
        whitelist = whitelist,
    )
}

/**
 * Ping test + availability filter + ping sort; wraps on narrow screens or
 * large fonts instead of scrolling horizontally (UX audit U2).
 *
 * The test button is disabled when the native library has no `ping` symbol
 * (UX audit U14) - the notice next to it explains why.
 */
@Composable
fun ServerPingControls(
    pingRunning: Boolean,
    pingUnavailable: Boolean,
    onlyAvailable: Boolean,
    sortByPing: Boolean,
    onPing: () -> Unit,
    onToggleOnlyAvailable: () -> Unit,
    onToggleSortByPing: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilledTonalButton(
            onClick = onPing,
            enabled = !pingRunning && !pingUnavailable,
            // A disabled button fades its content to 38 % (2.26:1 in the light
            // theme, D4); while a ping runs the label and the spinner are the
            // only feedback, so the disabled colors stay the readable pair.
            colors = ButtonDefaults.filledTonalButtonColors(
                disabledContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                disabledContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        ) {
            if (pingRunning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = LocalContentColor.current,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(6.dp))
            Text(
                stringResource(
                    if (pingRunning) R.string.ping_testing else R.string.ping_test,
                ),
            )
        }
        FilterChip(
            selected = onlyAvailable,
            onClick = onToggleOnlyAvailable,
            label = { Text(stringResource(R.string.ping_filter_available)) },
            leadingIcon = if (onlyAvailable) {
                {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            } else {
                null
            },
            // FilterChip's toggle is not exposed as "selected" to
            // accessibility services in this Material3 version; state it
            // explicitly so TalkBack announces the active filter.
            modifier = Modifier.semantics { selected = onlyAvailable },
        )
        FilterChip(
            selected = sortByPing,
            onClick = onToggleSortByPing,
            label = { Text(stringResource(R.string.ping_sort)) },
            leadingIcon = if (sortByPing) {
                {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            } else {
                null
            },
            modifier = Modifier.semantics { selected = sortByPing },
        )
    }
}

/** Honest notice when the native library has no `ping` symbol. */
@Composable
fun PingUnavailableNotice(modifier: Modifier = Modifier) {
    val colors = LocalSvStatusColors.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.warningContainer.copy(alpha = 0.85f),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = colors.onWarningContainer,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = stringResource(R.string.ping_unavailable_notice),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onWarningContainer,
            )
        }
    }
}

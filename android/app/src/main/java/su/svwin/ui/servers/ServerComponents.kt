package su.svwin.ui.servers

import android.annotation.SuppressLint
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import su.svwin.R
import su.svwin.data.OutboundEndpoint
import su.svwin.data.SubscriptionOutbound
import su.svwin.ui.connect.LatencyQuality
import su.svwin.ui.connect.latencyQuality
import su.svwin.ui.motion.SvMotion
import su.svwin.ui.motion.rememberReducedMotion
import su.svwin.ui.motion.rememberSvHaptics
import su.svwin.ui.theme.LocalSvAurora
import su.svwin.ui.theme.LocalSvBrand
import su.svwin.ui.theme.LocalSvStatusColors
import su.svwin.ui.theme.SvSize
import su.svwin.ui.theme.SvStatusColors
import su.svwin.ui.theme.tabular

/** Flag emoji of a server, or a neutral pin when no country is recognised. */
@Composable
fun ServerFlag(flag: String?, modifier: Modifier = Modifier) {
    val brand = LocalSvBrand.current
    if (flag != null) {
        // Decorative: the server name right next to it already says the
        // country, and TalkBack reads an emoji flag as a second name.
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = brand.glassFill,
            border = BorderStroke(1.dp, brand.glassBorder),
            modifier = modifier.clearAndSetSemantics { },
        ) {
            Text(
                text = flag,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
            )
        }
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
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.82f),
        border = BorderStroke(1.dp, LocalSvBrand.current.glassBorder),
        modifier = modifier,
    ) {
        Text(
            text = protocol,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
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
        // One number per server: the server round trip (TCP handshake,
        // median of several attempts). The through-tunnel time used to be
        // shown next to it, but it contains the TLS/REALITY handshake and
        // made the same server read as two different latencies.
        PingChipLabel.REAL,
        PingChipLabel.REAL_WITH_TCP,
        PingChipLabel.TCP_ONLY,
        -> stringResource(R.string.latency_value, (state as? PingState.Ok)?.rttMs ?: 0)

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
        border = BorderStroke(1.dp, chip.accent.copy(alpha = 0.45f)),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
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
 * Speed of a server as a row shows it: `12.3 Мбит/с`. One line, tabular
 * figures, nothing at all until a probe answered.
 */
@Composable
fun ServerSpeedLabel(mbps: Double?, modifier: Modifier = Modifier) {
    val value = speedMbpsValue(mbps)
    if (value != null) {
        Text(
            text = stringResource(R.string.server_speed_value, value),
            style = MaterialTheme.typography.bodySmall.tabular(),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

/**
 * Human grade of one server: a colored dot and one word («Отлично» …
 * «Плохо»), «≈» while the score rests on a single sample, and an honest
 * «Проверяется…»/«Нет данных» instead of a made-up grade.
 *
 * The word, not the number, is the primary reading: the score is a model, the
 * band is what the user decides with. Color follows the band, but the label
 * always carries the same meaning on its own.
 */
@Composable
fun ServerRatingBadge(
    rating: ServerRating,
    ping: PingState,
    modifier: Modifier = Modifier,
) {
    val aurora = LocalSvAurora.current
    val status = LocalSvStatusColors.current
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val accent by animateColorAsState(
        targetValue = when (rating.grade) {
            ServerGrade.EXCELLENT -> aurora.auroraLime
            ServerGrade.GOOD -> aurora.auroraCyan
            ServerGrade.FAIR -> aurora.auroraViolet
            ServerGrade.POOR -> scheme.error
            ServerGrade.UNKNOWN -> status.neutral
        },
        // SvMotion.effectsDefault is typed for Float; color needs its own
        // SpringSpec with the same feel.
        animationSpec = spring(
            dampingRatio = SvMotion.effectsDefault.dampingRatio,
            stiffness = SvMotion.effectsDefault.stiffness,
        ),
        label = "serverRatingAccent",
    )
    val label = when {
        rating.measured -> stringResource(ratingLabelRes(rating.grade))
        ping == PingState.Checking -> stringResource(R.string.rating_checking)
        else -> stringResource(R.string.rating_unknown)
    }
    val spoken = if (rating.provisional) {
        stringResource(R.string.rating_badge_description_provisional, label)
    } else {
        stringResource(R.string.rating_badge_description, label)
    }
    // One pop per grade change. `scale` is read in graphicsLayer only, so the
    // animation repaints the layer without recomposing the row.
    val scale = remember { Animatable(1f) }
    LaunchedEffect(rating.grade, reducedMotion) {
        if (rating.measured && !reducedMotion) {
            scale.snapTo(1.06f)
            scale.animateTo(1f, animationSpec = SvMotion.spatialFast)
        } else {
            scale.snapTo(1f)
        }
    }
    Surface(
        shape = CircleShape,
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = modifier
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            }
            .clearAndSetSemantics { contentDescription = spoken },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .background(accent, CircleShape),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (rating.provisional) {
                Text(
                    text = stringResource(R.string.rating_approx),
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/** The chip's detailed text is redundant while the grade already says it. */
fun ratingShowsPingDetails(ping: PingState): Boolean = when (ping) {
    is PingState.Ok, is PingState.Failed, PingState.Unavailable -> true
    PingState.Checking, PingState.Idle -> false
}

@StringRes
private fun ratingLabelRes(grade: ServerGrade): Int = when (grade) {
    ServerGrade.EXCELLENT -> R.string.rating_excellent
    ServerGrade.GOOD -> R.string.rating_good
    ServerGrade.FAIR -> R.string.rating_fair
    ServerGrade.POOR -> R.string.rating_poor
    ServerGrade.UNKNOWN -> R.string.rating_unknown
}

/**
 * Lime check of the selected server. The slot is always laid out so a row
 * never changes width when the choice moves; only the icon scales in and out.
 * Decorative: the row itself carries the selection semantics.
 */
@Composable
fun ServerSelectedCheck(selected: Boolean, modifier: Modifier = Modifier) {
    val aurora = LocalSvAurora.current
    val reducedMotion = rememberReducedMotion()
    // `scaleIn` takes a FiniteAnimationSpec, the reduced-motion helper returns
    // an AnimationSpec: pick the zero-duration tween explicitly.
    val scaleSpec = if (reducedMotion) tween<Float>(0) else SvMotion.spatialFast
    Box(modifier = modifier.size(SvSize.icon), contentAlignment = Alignment.Center) {
        AnimatedVisibility(
            visible = selected,
            enter = scaleIn(animationSpec = scaleSpec) + fadeIn(animationSpec = scaleSpec),
            exit = scaleOut(animationSpec = scaleSpec) + fadeOut(animationSpec = scaleSpec),
        ) {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = aurora.auroraLime,
                modifier = Modifier.size(SvSize.icon),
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
    val brand = LocalSvBrand.current
    val haptics = rememberSvHaptics()
    val rating = remember(ping, speedMbps) { ServerRating.compute(ping, speedMbps) }
    val shape = RoundedCornerShape(22.dp)
    // The animated colors are read in the draw phase; this holder rebuilds a
    // Brush only when the colors or the card size actually change instead of
    // allocating a new gradient on every frame (A13).
    val brushes = remember { ServerCardBrushes() }
    // Spring color/border transition instead of an instant swap: selection is
    // a spatial change and M3 Expressive motion keeps it continuous. The
    // animated values are read only inside drawBehind, so the animation does
    // not recompose the row on every frame.
    val containerStart = animateColorAsState(
        targetValue = if (selected) {
            brand.auroraViolet.copy(alpha = 0.34f)
        } else {
            brand.glassHighlight.copy(alpha = 0.72f)
        },
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "serverCardStart",
    )
    val containerEnd = animateColorAsState(
        targetValue = if (selected) {
            brand.auroraBlue.copy(alpha = 0.16f)
        } else {
            brand.glassFill.copy(alpha = 0.86f)
        },
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "serverCardEnd",
    )
    val borderColor = animateColorAsState(
        targetValue = if (selected) brand.auroraCyan.copy(alpha = 0.82f) else brand.glassBorder,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "serverCardBorder",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .drawBehind {
                val corner = CornerRadius(22.dp.toPx())
                drawRoundRect(
                    brush = brushes.background(
                        width = size.width,
                        height = size.height,
                        start = containerStart.value,
                        end = containerEnd.value,
                    ),
                    cornerRadius = corner,
                )
                if (selected) {
                    // Slim aurora accent on the leading edge.
                    drawRoundRect(
                        brush = brushes.accent(
                            height = size.height,
                            top = brand.auroraCyan,
                            bottom = brand.auroraViolet,
                        ),
                        topLeft = Offset(0f, 14.dp.toPx()),
                        size = Size(3.dp.toPx(), (size.height - 28.dp.toPx()).coerceAtLeast(0f)),
                        cornerRadius = CornerRadius(1.5.dp.toPx()),
                    )
                }
                // Always a border so the row does not shift when selected.
                drawRoundRect(
                    color = borderColor.value,
                    cornerRadius = corner,
                    style = Stroke(width = if (selected) 1.5.dp.toPx() else 1.dp.toPx()),
                )
            }
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = {
                    haptics.select()
                    onClick()
                },
            ),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = 10.dp,
                vertical = if (compact) 4.dp else 10.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                colors = RadioButtonDefaults.colors(
                    selectedColor = brand.auroraCyan,
                    unselectedColor = scheme.outline,
                ),
            )
            ServerFlag(flag = display.flag)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // Name first, grade after it. FlowRow instead of Row: at
                // 320 dp / fontScale 200 % a long name keeps its full line and
                // the badge wraps under it, while a Row would squeeze the name
                // to zero to fit the badge.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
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
                    ServerRatingBadge(rating = rating, ping = ping)
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (whitelist) WhitelistBadge()
                    ProtocolBadge(protocol = display.protocol)
                    // Numbers stay secondary and appear only when they add
                    // something the grade does not already say.
                    if (ratingShowsPingDetails(ping)) PingChip(state = ping)
                    speedMbps?.let { mbps -> ServerSpeedLabel(mbps = mbps) }
                    OutboundEndpoint.format(outbound.raw)?.let { endpoint ->
                        Text(
                            text = endpoint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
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
    val brand = LocalSvBrand.current
    val scheme = MaterialTheme.colorScheme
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
                containerColor = brand.auroraCyan.copy(alpha = 0.16f),
                contentColor = scheme.onSurface,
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
            colors = FilterChipDefaults.filterChipColors(
                containerColor = brand.glassFill,
                labelColor = scheme.onSurface,
                selectedContainerColor = brand.auroraCyan.copy(alpha = 0.22f),
                selectedLabelColor = scheme.onSurface,
                selectedLeadingIconColor = brand.auroraCyan,
            ),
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
            colors = FilterChipDefaults.filterChipColors(
                containerColor = brand.glassFill,
                labelColor = scheme.onSurface,
                selectedContainerColor = brand.auroraCyan.copy(alpha = 0.22f),
                selectedLabelColor = scheme.onSurface,
                selectedLeadingIconColor = brand.auroraCyan,
            ),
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

/**
 * Brush cache of one server card.
 *
 * The card background is a two-color gradient whose colors animate, and the
 * selected accent is a static vertical gradient. Both used to be rebuilt
 * inside `drawBehind` on every frame, allocating a Brush and a list each time
 * (A13). This holder compares the key first: at rest, and whenever only the
 * draw phase re-runs for an unrelated reason, the same Brush is reused. It is
 * mutated from the draw phase only, so it is not snapshot state and never
 * schedules recomposition.
 */
private class ServerCardBrushes {
    private var backgroundWidth = Float.NaN
    private var backgroundHeight = Float.NaN
    private var backgroundStart: Color = Color.Unspecified
    private var backgroundEnd: Color = Color.Unspecified
    private var backgroundBrush: Brush? = null

    fun background(width: Float, height: Float, start: Color, end: Color): Brush {
        val cached = backgroundBrush
        if (cached != null &&
            width == backgroundWidth &&
            height == backgroundHeight &&
            start == backgroundStart &&
            end == backgroundEnd
        ) {
            return cached
        }
        backgroundWidth = width
        backgroundHeight = height
        backgroundStart = start
        backgroundEnd = end
        return Brush.linearGradient(
            colors = listOf(start, end),
            start = Offset.Zero,
            end = Offset(width, height),
        ).also { backgroundBrush = it }
    }

    private var accentHeight = Float.NaN
    private var accentTop: Color = Color.Unspecified
    private var accentBottom: Color = Color.Unspecified
    private var accentBrush: Brush? = null

    fun accent(height: Float, top: Color, bottom: Color): Brush {
        val cached = accentBrush
        if (cached != null &&
            height == accentHeight &&
            top == accentTop &&
            bottom == accentBottom
        ) {
            return cached
        }
        accentHeight = height
        accentTop = top
        accentBottom = bottom
        return Brush.verticalGradient(listOf(top, bottom)).also { accentBrush = it }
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

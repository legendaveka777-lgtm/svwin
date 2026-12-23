package su.svwin.ui.connect

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import su.svwin.R
import su.svwin.data.ServerWhitelist
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionState
import su.svwin.data.SubscriptionTraffic
import su.svwin.data.SubscriptionsState
import su.svwin.data.whitelistMarkers
import su.svwin.ui.components.LocalSnackbarHostState
import su.svwin.ui.components.SvEmptyState
import su.svwin.ui.components.SvErrorBanner
import su.svwin.ui.components.SvInlineEmpty
import su.svwin.ui.components.disclosureRotation
import su.svwin.ui.motion.SvMotion
import su.svwin.ui.motion.rememberReducedMotion
import su.svwin.ui.motion.rememberSvHaptics
import su.svwin.ui.motion.withReducedMotion
import su.svwin.ui.servers.ConnectBlockReason
import su.svwin.ui.servers.ConnectGuard
import su.svwin.ui.servers.KeyedServer
import su.svwin.ui.servers.PingState
import su.svwin.ui.servers.PingUnavailableNotice
import su.svwin.ui.servers.ServerDisplayParser
import su.svwin.ui.servers.ServerGroup
import su.svwin.ui.servers.ServerGroups
import su.svwin.ui.servers.ServerPingControls
import su.svwin.ui.servers.ServerRow
import su.svwin.ui.servers.SubscriptionTitle
import su.svwin.ui.servers.SubscriptionTrafficInfo
import su.svwin.ui.servers.animateServerItem
import su.svwin.ui.servers.connectGuard
import su.svwin.ui.servers.keyedServers
import su.svwin.ui.servers.pingStateFor
import su.svwin.ui.servers.visibleServers
import su.svwin.ui.theme.LocalSvAurora
import su.svwin.ui.theme.LocalSvBrand
import su.svwin.ui.theme.LocalSvStatusColors
import su.svwin.ui.theme.SvRadius
import su.svwin.ui.theme.SvSize
import su.svwin.ui.theme.SvSpacing
import su.svwin.ui.theme.tabular
import su.svwin.vpn.VpnStatus

@Composable
fun ConnectScreen(
    viewModel: ConnectViewModel = viewModel(),
    onOpenServers: () -> Unit = {},
) {
    val context = LocalContext.current
    val status by viewModel.status.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val subscription by viewModel.subscription.collectAsStateWithLifecycle()
    val subscriptions by viewModel.subscriptions.collectAsStateWithLifecycle()
    val panelExpanded by viewModel.panelExpanded.collectAsStateWithLifecycle()
    val haptics = rememberSvHaptics()

    val guard = connectGuard(subscription.selected, status)
    val action = connectAction(status)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Disconnecting is the primary action of a connected tunnel; the guard
    // only governs starting a new attempt.
    val connectEnabled = guard.enabled || status == VpnStatus.CONNECTED

    var pickerVisible by remember { mutableStateOf(false) }

    // One haptic per state change, not per frame: success on a live tunnel,
    // error on a failed attempt. The initial state never fires.
    var previousStatus by remember { mutableStateOf(status) }
    LaunchedEffect(status) {
        when {
            status == VpnStatus.CONNECTED && previousStatus != VpnStatus.CONNECTED -> haptics.success()
            status == VpnStatus.ERROR && previousStatus != VpnStatus.ERROR -> haptics.error()
        }
        previousStatus = status
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.connect()
        } else {
            viewModel.onPermissionDenied()
        }
    }
    val snackbarHostState = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    val notificationsDisabled = stringResource(R.string.notifications_disabled)
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        // The tunnel does not depend on the notification permission, but a
        // denied permission means the VPN status is invisible in the shade:
        // say so instead of dropping the result silently.
        if (!granted) {
            scope.launch { snackbarHostState?.showSnackbar(notificationsDisabled) }
        }
    }

    fun requestConnect() {
        if (!guard.enabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            viewModel.connect()
        }
    }

    LaunchedEffect(status, lifecycle) {
        if (status != VpnStatus.CONNECTED) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                viewModel.refreshStats()
                delay(STATS_POLL_MS)
            }
        }
    }

    // The once-a-minute re-measure ticker lives in the ViewModel: it runs
    // only while this screen is STARTED and stops in the background, so a
    // hidden tab costs nothing. ON_START/ON_STOP (not RESUME) also keeps it
    // running when a dialog is on top but the screen is still visible.
    DisposableEffect(lifecycle, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.setVisible(true)
                Lifecycle.Event.ON_STOP -> viewModel.setVisible(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            viewModel.setVisible(false)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        ConnectBackdrop()
        ConnectContent(
            viewModel = viewModel,
            status = status,
            error = error,
            subscription = subscription,
            subscriptions = subscriptions,
            expanded = panelExpanded,
            guard = guard,
            connectEnabled = connectEnabled,
            onConnect = {
                when (action) {
                    ConnectAction.CONNECT, ConnectAction.RETRY -> requestConnect()
                    ConnectAction.DISCONNECT -> viewModel.disconnect()
                    ConnectAction.CANCEL -> Unit
                }
            },
            onCancel = viewModel::disconnect,
            onOpenServers = onOpenServers,
            onRetry = { requestConnect() },
            onDismissError = viewModel::dismissError,
            onQuickPick = { pickerVisible = true },
        )
    }

    if (pickerVisible) {
        QuickServerPickerHost(
            viewModel = viewModel,
            subscriptions = subscriptions,
            onDismiss = { pickerVisible = false },
            onOpenSubscriptions = {
                pickerVisible = false
                onOpenServers()
            },
        )
    }
}

/**
 * The whole Connect screen is one [LazyColumn]: header, connect orb, server
 * sheet, traffic and latency are items of the same list. Happ-like: a single
 * swipe moves everything, and the server list is not a scroll area of its own
 * (§8.3 forbids nested vertical lists).
 *
 * Ping state is collected here rather than one level up so the orb and the
 * status header are not recomposed by ping updates; each server row reads its
 * own chip state inside its item.
 */
@Composable
private fun ConnectContent(
    viewModel: ConnectViewModel,
    status: VpnStatus,
    error: String?,
    subscription: SubscriptionState,
    subscriptions: SubscriptionsState,
    expanded: Boolean,
    guard: ConnectGuard,
    connectEnabled: Boolean,
    onConnect: () -> Unit,
    onCancel: () -> Unit,
    onOpenServers: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    onQuickPick: () -> Unit,
) {
    // Held as a State, not read here: rows read it through derivedStateOf, so
    // a ping result recomposes only the chip that changed instead of the whole
    // page. It is read here only when the user asks for ping ordering.
    val pings: State<Map<String, PingState>> = viewModel.pings.collectAsStateWithLifecycle()
    val speeds: State<Map<String, Double>> = viewModel.speeds.collectAsStateWithLifecycle()
    val pingRunning by viewModel.pingRunning.collectAsStateWithLifecycle()
    val pingUnavailable by viewModel.pingUnavailable.collectAsStateWithLifecycle()
    val onlyAvailable by viewModel.onlyAvailable.collectAsStateWithLifecycle()
    val sortByPing by viewModel.sortByPing.collectAsStateWithLifecycle()
    val collapsedGroups by viewModel.collapsedGroups.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val autoModeProgress by viewModel.autoModeProgress.collectAsStateWithLifecycle()
    val autoModeFallbackWarning by viewModel.autoModeFallbackWarning.collectAsStateWithLifecycle()

    DisposableEffect(viewModel) {
        onDispose { viewModel.cancelPing() }
    }

    val servers = subscription.selectableOutbounds
    LaunchedEffect(servers) { viewModel.testPingIfNeeded() }

    val pingOrdering = onlyAvailable || sortByPing
    val pingsForOrdering = if (pingOrdering) pings.value else emptyMap()
    val whitelistMarkers = remember(settings.whitelistMarker, settings.whitelistLastResort) {
        settings.whitelistMarkers()
    }
    val visible = remember(servers, pingsForOrdering, onlyAvailable, sortByPing, whitelistMarkers) {
        visibleServers(servers, pingsForOrdering, onlyAvailable, sortByPing, whitelistMarkers)
    }
    val groups = remember(subscriptions.enabledRecords, subscription.loaded?.meta?.title, visible) {
        val enabled = subscriptions.enabledRecords
        if (enabled.size <= 1) {
            ServerGroups.build(listOf(subscription.loaded?.meta?.title to visible))
        } else {
            enabled.mapNotNull { record ->
                val servers = visible.filter { it.subscriptionId == record.id }
                if (servers.isEmpty()) {
                    null
                } else {
                    ServerGroup(title = record.title, servers = servers, id = record.id)
                }
            }
        }
    }
    val keyedGroups: List<Pair<ServerGroup, List<KeyedServer>>> = remember(groups) {
        groups.map { group -> group to keyedServers(group.servers) }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .selectableGroup(),
        contentPadding = PaddingValues(horizontal = SvSpacing.lg, vertical = SvSpacing.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(SvSpacing.sm),
    ) {
        item(key = "status") { StatusHeader(status = status, viewModel = viewModel) }
        item(key = "connect") {
            ConnectBlock(
                status = status,
                guard = guard,
                connectEnabled = connectEnabled,
                hasSubscription = subscription.loaded != null,
                hasSavedSubscriptions = subscriptions.records.isNotEmpty(),
                onConnect = onConnect,
                onCancel = onCancel,
                onOpenServers = onOpenServers,
            )
        }
        autoModeProgress?.let { progress ->
            item(key = "auto-mode-progress") {
                AutoModeProgressRow(progress = progress)
            }
        }
        if (autoModeFallbackWarning) {
            item(key = "auto-mode-fallback") {
                SvErrorBanner(
                    message = stringResource(R.string.connect_auto_mode_fallback_warning),
                    onDismiss = viewModel::dismissAutoModeFallbackWarning,
                )
            }
        }
        if (error != null) {
            item(key = "error") {
                SvErrorBanner(
                    message = error,
                    onRetry = onRetry,
                    onDismiss = onDismissError,
                )
            }
        }
        item(key = "health") { HealthSection(viewModel = viewModel, enabled = settings.healthCheck) }
        serverSection(
            viewModel = viewModel,
            subscription = subscription,
            subscriptionName = subscriptions.active?.title.orEmpty(),
            multipleSubscriptions = subscriptions.enabledRecords.size > 1,
            expanded = expanded,
            pings = pings,
            speeds = speeds,
            pingRunning = pingRunning,
            pingUnavailable = pingUnavailable,
            onlyAvailable = onlyAvailable,
            sortByPing = sortByPing,
            collapsedGroups = collapsedGroups,
            groups = keyedGroups,
            showNoAvailable = visible.isEmpty() && onlyAvailable,
            compact = settings.compactList,
            autoModeFull = settings.autoModeFull,
            whitelistMarkers = whitelistMarkers,
            onOpenServers = onOpenServers,
            onQuickPick = onQuickPick,
        )
        if (settings.showSpeed || subscription.loaded != null) {
            item(key = "traffic") {
                TrafficSection(
                    viewModel = viewModel,
                    traffic = subscription.traffic,
                    hasSubscription = subscription.loaded != null,
                )
            }
        }
        item(key = "latency") {
            SelectedLatency(viewModel = viewModel, selected = subscription.selected)
        }
    }
}

/**
 * Server sheet of the Connect screen as items of the page list: panel header,
 * ping controls, group headers and server rows.
 */
private fun LazyListScope.serverSection(
    viewModel: ConnectViewModel,
    subscription: SubscriptionState,
    subscriptionName: String,
    multipleSubscriptions: Boolean,
    expanded: Boolean,
    pings: State<Map<String, PingState>>,
    speeds: State<Map<String, Double>>,
    pingRunning: Boolean,
    pingUnavailable: Boolean,
    onlyAvailable: Boolean,
    sortByPing: Boolean,
    collapsedGroups: Set<String>,
    groups: List<Pair<ServerGroup, List<KeyedServer>>>,
    showNoAvailable: Boolean,
    compact: Boolean,
    autoModeFull: Boolean,
    whitelistMarkers: List<String>,
    onOpenServers: () -> Unit,
    onQuickPick: () -> Unit,
) {
    if (subscription.loaded == null) {
        // Nothing to pick from: no subscription card, no filters - just
        // the empty state that leads to adding a subscription.
        item(key = "servers-empty") { EmptyServers(onOpenServers = onOpenServers) }
        return
    }
    item(key = "servers-header") {
        ServerPanelHeader(
            state = subscription,
            subscriptionName = subscriptionName,
            multipleSubscriptions = multipleSubscriptions,
            expanded = expanded,
            onToggle = viewModel::togglePanel,
            onQuickPick = onQuickPick,
            onOpenServers = onOpenServers,
        )
    }
    if (!expanded) return
    item(key = "servers-controls") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ServerPingControls(
                pingRunning = pingRunning,
                pingUnavailable = pingUnavailable,
                onlyAvailable = onlyAvailable,
                sortByPing = sortByPing,
                onPing = viewModel::testPing,
                onToggleOnlyAvailable = viewModel::toggleOnlyAvailable,
                onToggleSortByPing = viewModel::toggleSortByPing,
            )
            if (pingUnavailable) {
                PingUnavailableNotice()
            }
            if (!autoModeFull) {
                // The ping chips order the list; they never choose the server
                // of the next connection while full auto is off.
                Text(
                    text = stringResource(R.string.ping_controls_auto_off_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (subscription.selectableOutbounds.isEmpty()) {
        item(key = "servers-empty") { EmptyServers(onOpenServers = onOpenServers) }
        return
    }
    val multipleGroups = groups.size > 1
    groups.forEach { (group, keyed) ->
        // One subscription: the panel header above already carries the name,
        // the count and the collapse control, so a group header is a duplicate (D6).
        if (multipleGroups) {
            item(key = "group:${group.key}") {
                GroupHeader(
                    group = group,
                    collapsed = group.key in collapsedGroups,
                    onToggle = { viewModel.toggleGroup(group.key) },
                )
            }
        }
        if (!multipleGroups || group.key !in collapsedGroups) {
            items(
                items = keyed,
                key = { it.key },
                contentType = { "server" },
            ) { keyedServer ->
                val outbound = keyedServer.outbound
                ServerRow(
                    outbound = outbound,
                    selected = subscription.isSelected(outbound),
                    pings = pings,
                    compact = compact,
                    speeds = speeds,
                    whitelist = ServerWhitelist.matches(outbound, whitelistMarkers),
                    onClick = { viewModel.select(outbound.subscriptionId, outbound.tag) },
                    modifier = animateServerItem(),
                )
            }
        }
    }
    if (showNoAvailable) {
        item(key = "no-available") {
            SvInlineEmpty(
                title = stringResource(R.string.ping_filter_empty_title),
                body = stringResource(R.string.ping_filter_empty),
                actionLabel = stringResource(R.string.ping_filter_reset),
                onAction = viewModel::toggleOnlyAvailable,
            )
        }
    }
}

/** Leaf: only the latency chip recomposes when ping results change. */
@Composable
private fun SelectedLatency(viewModel: ConnectViewModel, selected: SubscriptionOutbound?) {
    val pings = viewModel.pings.collectAsStateWithLifecycle()
    // The state is read inside derivedStateOf, so an unrelated server's result
    // does not recompose this chip.
    val latencyMs by remember(selected) {
        derivedStateOf {
            (selected?.let { pingStateFor(it, pings.value) } as? PingState.Ok)?.rttMs
        }
    }
    LatencyRow(latencyMs = latencyMs)
}

@Composable
private fun ConnectBackdrop() {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(
                    Brush.verticalGradient(
                        colors = listOf(
                            scheme.primary.copy(alpha = 0.14f),
                            scheme.surface.copy(alpha = 0f),
                            scheme.tertiary.copy(alpha = 0.10f),
                        ),
                    ),
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(scheme.primary.copy(alpha = 0.12f), Color.Transparent),
                        center = Offset(size.width * 0.5f, size.height * 0.28f),
                        radius = size.minDimension * 0.7f,
                    ),
                    radius = size.minDimension * 0.7f,
                    center = Offset(size.width * 0.5f, size.height * 0.28f),
                )
            },
    )
}

/**
 * Centered status pill: a dot, the state name and the hint below it, as in the
 * pre-redesign Connect screen. The session timer only appears on a live tunnel.
 */
@Composable
private fun StatusHeader(status: VpnStatus, viewModel: ConnectViewModel) {
    val colors = LocalSvStatusColors.current
    val brand = LocalSvBrand.current
    val statusColor by animateColorAsState(
        targetValue = when (status) {
            VpnStatus.DISCONNECTED -> MaterialTheme.colorScheme.onSurfaceVariant
            VpnStatus.CONNECTING, VpnStatus.CHECKING -> colors.warning
            VpnStatus.CONNECTED -> colors.success
            VpnStatus.ERROR -> MaterialTheme.colorScheme.error
        },
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "statusColor",
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
            border = BorderStroke(1.dp, brand.glassBorder),
            modifier = Modifier.semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
            },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SvSpacing.sm),
                modifier = Modifier.padding(horizontal = SvSpacing.xl, vertical = SvSpacing.sm),
            ) {
                // Read in the draw phase: the color spring animates without
                // recomposing the header on every frame.
                Box(
                    modifier = Modifier
                        .size(SvSize.statusDot)
                        .drawBehind {
                            drawCircle(
                                color = statusColor.copy(alpha = 0.24f),
                                radius = size.minDimension / 2f,
                            )
                            drawCircle(
                                color = statusColor,
                                radius = size.minDimension * 0.36f,
                            )
                        },
                )
                AnimatedContent(
                    targetState = status,
                    transitionSpec = {
                        (
                            fadeIn(animationSpec = tween(220)) +
                                slideInVertically(animationSpec = tween(220)) { it / 3 }
                            ) togetherWith (
                            fadeOut(animationSpec = tween(120)) +
                                slideOutVertically(animationSpec = tween(120)) { -it / 3 }
                            )
                    },
                    label = "statusLabel",
                ) { state ->
                    // During the transition both texts exist; the outgoing one is
                    // hidden from TalkBack so a live region does not announce two
                    // different statuses.
                    val outgoing = state != status
                    Text(
                        text = stringResource(statusLabelRes(state)),
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (outgoing) {
                            Modifier.semantics { hideFromAccessibility() }
                        } else {
                            Modifier
                        },
                    )
                }
            }
        }
        Text(
            text = stringResource(statusHintRes(status)),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = SvSpacing.xxs, start = SvSpacing.lg, end = SvSpacing.lg),
        )
        AnimatedVisibility(
            visible = status == VpnStatus.CONNECTED,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            SessionTimer(viewModel = viewModel)
        }
    }
}

/**
 * Leaf composable: only the 1 Hz uptime text recomposes, not the whole screen.
 */
@Composable
private fun SessionTimer(viewModel: ConnectViewModel) {
    val stats by viewModel.stats.collectAsStateWithLifecycle()
    Text(
        text = Formatting.duration(stats?.uptimeMs ?: 0L),
        style = MaterialTheme.typography.displaySmall.tabular(),
        color = MaterialTheme.colorScheme.onSurface,
    )
}

/** Full-auto probe progress; the Cancel button below the connect orb stops it. */
@Composable
private fun AutoModeProgressRow(progress: AutoModeProgress) {
    Surface(
        shape = RoundedCornerShape(SvRadius.card),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(
            modifier = Modifier.padding(SvSpacing.card),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(
                    if (progress.phase == AutoModePhase.SPEED) {
                        R.string.connect_auto_mode_checking_speed
                    } else {
                        R.string.connect_auto_mode_checking
                    },
                    progress.done,
                    progress.total,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
            LinearProgressIndicator(
                progress = { progress.fraction },
                modifier = Modifier.fillMaxWidth(),
            )
            if (progress.restricted) {
                Text(
                    text = stringResource(R.string.connect_auto_mode_restricted),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Center block: the round connect orb and the action label under it. The label
 * is the state hint ("Подключить", "Отключить", "Повторить", a guard message)
 * and stays clickable when it can act, so the whole middle of the screen is
 * one control with a single obvious target.
 */
@Composable
private fun ConnectBlock(
    status: VpnStatus,
    guard: ConnectGuard,
    connectEnabled: Boolean,
    hasSubscription: Boolean,
    hasSavedSubscriptions: Boolean,
    onConnect: () -> Unit,
    onCancel: () -> Unit,
    onOpenServers: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center) {
            ConnectAura(status = status)
            ConnectPulse(
                visible = status == VpnStatus.CONNECTED,
                color = LocalSvStatusColors.current.success,
            )
            ConnectOrb(status = status, enabled = connectEnabled, onClick = onConnect)
        }
        Spacer(Modifier.height(SvSpacing.sm))
        ConnectActionLabel(
            status = status,
            guard = guard,
            hasSubscription = hasSubscription,
            hasSavedSubscriptions = hasSavedSubscriptions,
            onConnect = onConnect,
            onCancel = onCancel,
            onOpenServers = onOpenServers,
        )
    }
}

@Composable
private fun ConnectActionLabel(
    status: VpnStatus,
    guard: ConnectGuard,
    hasSubscription: Boolean,
    hasSavedSubscriptions: Boolean,
    onConnect: () -> Unit,
    onCancel: () -> Unit,
    onOpenServers: () -> Unit,
) {
    val haptics = rememberSvHaptics()
    if (status == VpnStatus.CONNECTING || status == VpnStatus.CHECKING) {
        TextButton(
            onClick = {
                haptics.tap()
                onCancel()
            },
            modifier = Modifier.heightIn(min = SvSize.minTouch),
        ) {
            Text(
                text = stringResource(R.string.connect_action_cancel),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        return
    }
    val opensSubscription = !hasSubscription &&
        !guard.enabled &&
        guard.block == ConnectBlockReason.NO_SERVER
    val clickable = opensSubscription || guard.enabled || status == VpnStatus.CONNECTED
    val label = connectHint(
        status = status,
        guard = guard,
        hasSubscription = hasSubscription,
        hasSavedSubscriptions = hasSavedSubscriptions,
    )
    Text(
        text = label,
        style = MaterialTheme.typography.titleLarge,
        color = if (opensSubscription) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        textAlign = TextAlign.Center,
        modifier = if (clickable) {
            Modifier
                .clip(RoundedCornerShape(SvRadius.field))
                .clickable(
                    onClickLabel = if (opensSubscription) {
                        stringResource(R.string.servers_add_subscription)
                    } else {
                        label
                    },
                    onClick = {
                        haptics.tap()
                        if (opensSubscription) onOpenServers() else onConnect()
                    },
                )
                // 12 dp vertical padding around a 24 dp line is 48 dp
                // only at fontScale 1: keep the floor explicit.
                .heightIn(min = SvSize.minTouch)
                .padding(horizontal = SvSpacing.md, vertical = SvSpacing.md)
        } else {
            Modifier.padding(horizontal = SvSpacing.md, vertical = SvSpacing.md)
        },
    )
    if (!guard.enabled && guard.block == ConnectBlockReason.UNSUPPORTED_SERVER) {
        Text(
            text = stringResource(R.string.connect_guard_unsupported),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = SvSpacing.xl, vertical = SvSpacing.xs),
        )
    }
}

@Composable
private fun connectHint(
    status: VpnStatus,
    guard: ConnectGuard,
    hasSubscription: Boolean,
    hasSavedSubscriptions: Boolean,
): String = when {
    !guard.enabled && guard.block == ConnectBlockReason.NO_SERVER && !hasSubscription &&
        hasSavedSubscriptions -> stringResource(R.string.subscriptions_all_disabled_title)

    !guard.enabled && guard.block == ConnectBlockReason.NO_SERVER && !hasSubscription ->
        stringResource(R.string.connect_guard_no_subscription)

    !guard.enabled && guard.block == ConnectBlockReason.NO_SERVER ->
        stringResource(R.string.connect_guard_no_server)

    status == VpnStatus.CONNECTED -> stringResource(R.string.connect_action_disconnect)
    status == VpnStatus.ERROR -> stringResource(R.string.connect_action_retry)
    else -> stringResource(R.string.connect_action_connect)
}

@Composable
private fun ConnectAura(status: VpnStatus) {
    val colors = LocalSvStatusColors.current
    val color = when (status) {
        VpnStatus.DISCONNECTED -> MaterialTheme.colorScheme.primary
        VpnStatus.CONNECTING, VpnStatus.CHECKING -> colors.warning
        VpnStatus.CONNECTED -> colors.success
        VpnStatus.ERROR -> MaterialTheme.colorScheme.error
    }
    // A radial gradient instead of Modifier.blur: the glow stays a perfect
    // circle (a blurred square layer can leak its bounds on some GPUs) and
    // looks the same before Android 12, where blur is a no-op.
    Box(
        modifier = Modifier
            .size(ORB_SIZE + 48.dp)
            .drawBehind {
                val radius = size.minDimension / 2f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(color.copy(alpha = 0.30f), Color.Transparent),
                        center = center,
                        radius = radius,
                    ),
                    radius = radius,
                )
            },
    )
}

@Composable
private fun ConnectPulse(visible: Boolean, color: Color) {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val reducedMotion = rememberReducedMotion()
    if (!visible || reducedMotion || !lifecycleState.isAtLeast(Lifecycle.State.STARTED)) return
    val transition = rememberInfiniteTransition(label = "connectPulse")
    val scale = transition.animateFloat(
        initialValue = 1f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseScale",
    )
    val alpha = transition.animateFloat(
        initialValue = 0.6f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseAlpha",
    )
    Box(
        modifier = Modifier
            .size(ORB_SIZE - 16.dp)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                this.alpha = alpha.value
            }
            .drawBehind {
                drawCircle(
                    color = color,
                    radius = size.minDimension / 2f,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()),
                )
            },
    )
}

/**
 * The connect control: a round orb with a lock (idle), progress ring
 * (connecting) or check/warning icon (connected/error), a thin double rim and
 * a soft cyan→violet interior. Press shrinks it with a spring; the tap fires a
 * haptic and the ripple. Ring pulses stop under reduced motion and in the
 * background.
 */
@Composable
private fun ConnectOrb(status: VpnStatus, enabled: Boolean, onClick: () -> Unit) {
    val brand = LocalSvBrand.current
    val aurora = LocalSvAurora.current
    val haptics = rememberSvHaptics()
    val reducedMotion = rememberReducedMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val connecting = status == VpnStatus.CONNECTING || status == VpnStatus.CHECKING
    val clickable = enabled && !connecting
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && clickable) SvMotion.pressScale else 1f,
        animationSpec = SvMotion.spatialFast.withReducedMotion(reducedMotion),
        label = "orbPress",
    )
    val (first, second) = when (status) {
        VpnStatus.DISCONNECTED -> aurora.auroraCyan to aurora.auroraViolet
        VpnStatus.CONNECTING, VpnStatus.CHECKING -> brand.auroraBlue to brand.auroraCyan
        VpnStatus.CONNECTED -> aurora.auroraLime to brand.auroraCyan
        VpnStatus.ERROR -> MaterialTheme.colorScheme.error to brand.auroraMagenta
    }
    val glow by animateColorAsState(
        targetValue = first,
        animationSpec = tween(durationMillis = 320),
        label = "orbGlow",
    )
    val action = connectAction(status)
    val actionLabel = stringResource(connectActionLabelRes(action))
    val buttonName = stringResource(connectButtonNameRes(action))
    val stateLabel = stringResource(statusLabelRes(status))
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    // A dark glyph reads on the bright orb in both themes; the light theme
    // needs its own ink because brand.orbContent is white there.
    val ink = if (dark) brand.orbContent else MaterialTheme.colorScheme.onPrimaryContainer

    OrbRingPulse(visible = connecting, color = glow)

    Box(
        modifier = Modifier
            .size(ORB_SIZE)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(CircleShape)
            // Painted before the clickable node so the ripple stays on top
            // of the orb fill instead of being covered by it.
            .drawBehind {
                val radius = size.minDimension / 2f
                drawCircle(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            first.copy(alpha = 0.42f),
                            second.copy(alpha = 0.24f),
                        ),
                        start = Offset.Zero,
                        end = Offset(size.width, size.height),
                    ),
                )
                // Interior light: off-center so the orb reads as lit, not flat.
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color.White.copy(alpha = 0.32f), Color.Transparent),
                        center = Offset(size.width * 0.28f, size.height * 0.22f),
                        radius = radius * 1.1f,
                    ),
                )
                // Thin double rim, like the old design.
                drawCircle(
                    color = first.copy(alpha = 0.55f),
                    radius = radius - 1.5.dp.toPx(),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.5.dp.toPx()),
                )
                drawCircle(
                    color = second.copy(alpha = 0.40f),
                    radius = radius - 10.dp.toPx(),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx()),
                )
            }
            .clickable(
                enabled = clickable,
                interactionSource = interactionSource,
                indication = ripple(bounded = true),
                role = Role.Button,
                onClickLabel = actionLabel,
                onClick = {
                    // Tactile confirmation with the ripple: the tap started a
                    // connection change, not just a visual press.
                    haptics.tap()
                    onClick()
                },
            )
            // One focus stop for the whole orb: its icon or progress must not
            // be announced as another control.
            .semantics(mergeDescendants = true) {
                contentDescription = buttonName
                stateDescription = stateLabel
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = status,
            transitionSpec = {
                fadeIn(animationSpec = tween(180)) togetherWith fadeOut(animationSpec = tween(120))
            },
            label = "orbContent",
        ) { state ->
            when (state) {
                VpnStatus.CONNECTING, VpnStatus.CHECKING -> CircularProgressIndicator(
                    modifier = Modifier.size(ORB_ICON),
                    strokeWidth = 3.dp,
                    color = ink,
                )

                VpnStatus.CONNECTED -> Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = ink,
                    modifier = Modifier.size(ORB_ICON),
                )

                VpnStatus.ERROR -> Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = null,
                    tint = ink,
                    modifier = Modifier.size(ORB_ICON),
                )

                VpnStatus.DISCONNECTED -> Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = null,
                    tint = ink,
                    modifier = Modifier.size(ORB_ICON),
                )
            }
        }
    }
}

/** Two expanding rings while a connection is being established. */
@Composable
private fun OrbRingPulse(visible: Boolean, color: Color) {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val reducedMotion = rememberReducedMotion()
    if (!visible || reducedMotion || !lifecycleState.isAtLeast(Lifecycle.State.STARTED)) return
    val transition = rememberInfiniteTransition(label = "orbRing")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "orbRingProgress",
    )
    Box(
        modifier = Modifier
            .size(ORB_SIZE)
            .drawBehind {
                val radius = size.minDimension / 2f
                val second = (progress + 0.5f) % 1f
                drawCircle(
                    color = color.copy(alpha = (1f - progress) * 0.35f),
                    radius = radius * (1f + progress * 0.35f),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()),
                )
                drawCircle(
                    color = color.copy(alpha = (1f - second) * 0.25f),
                    radius = radius * (1f + second * 0.35f),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx()),
                )
            },
    )
}

@Composable
private fun ServerPanelHeader(
    state: SubscriptionState,
    subscriptionName: String,
    multipleSubscriptions: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onQuickPick: () -> Unit,
    onOpenServers: () -> Unit,
) {
    val selected = state.selected
    val toggleLabel = stringResource(
        if (expanded) R.string.action_collapse else R.string.action_expand,
    )
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium),
        label = "panelArrow",
    )
    Surface(
        onClick = onToggle,
        shape = RoundedCornerShape(SvRadius.card),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
        // The chevron is decorative, so the row itself carries the action
        // name ("Развернуть"/"Свернуть") for TalkBack.
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                onClick(label = toggleLabel) {
                    onToggle()
                    true
                }
            },
    ) {
        Row(
            modifier = Modifier.padding(
                start = SvSpacing.md,
                top = SvSpacing.sm,
                bottom = SvSpacing.sm,
                end = SvSpacing.xs,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                if (multipleSubscriptions) {
                    // Several subscriptions: the icon is the compact switcher
                    // that opens the quick picker; the card body still toggles
                    // the inline list.
                    IconButton(onClick = onQuickPick, modifier = Modifier.size(40.dp)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.List,
                            contentDescription = stringResource(R.string.connect_ui_quick_pick),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.List,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = SvSpacing.md),
            ) {
                SubscriptionTitle(
                    title = subscriptionName.ifBlank { state.loaded?.meta?.title },
                )
                Text(
                    text = if (expanded) {
                        stringResource(R.string.subscription_meta_servers, state.selectableOutbounds.size)
                    } else {
                        selected?.let {
                            stringResource(
                                R.string.connect_server_selected,
                                ServerDisplayParser.parse(it).name,
                            )
                        } ?: stringResource(R.string.connect_server_none)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onOpenServers) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = stringResource(R.string.server_card_open),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(end = 8.dp)
                    .graphicsLayer { rotationZ = rotation },
            )
        }
    }
}

@Composable
private fun GroupHeader(group: ServerGroup, collapsed: Boolean, onToggle: () -> Unit) {
    val rotation by animateFloatAsState(
        targetValue = disclosureRotation(collapsed),
        animationSpec = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium),
        label = "groupArrow",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SvSize.minTouch)
            .clip(RoundedCornerShape(SvRadius.field))
            .clickable(
                onClickLabel = stringResource(
                    if (collapsed) R.string.action_expand else R.string.action_collapse,
                ),
                onClick = onToggle,
            )
            .padding(horizontal = SvSpacing.sm, vertical = SvSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.KeyboardArrowDown,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.graphicsLayer { rotationZ = rotation },
        )
        SubscriptionTitle(
            title = group.title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = SvSpacing.sm),
        )
        Text(
            text = stringResource(R.string.subscription_meta_servers, group.servers.size),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EmptyServers(onOpenServers: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(SvRadius.card),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        SvEmptyState(
            icon = Icons.AutoMirrored.Filled.List,
            title = stringResource(R.string.servers_empty_title),
            body = stringResource(R.string.servers_empty_body),
            actionLabel = stringResource(R.string.servers_add_subscription),
            onAction = onOpenServers,
        )
    }
}

/**
 * Diagnostics card of the tunnel: active server, attempt and the last check
 * result. Hidden unless the connectivity check is enabled (off by default)
 * and until the first attempt, so a fresh screen stays clean; raw probe lines
 * live only in the shareable diagnostics report, not here (D10).
 */
@Composable
private fun HealthSection(viewModel: ConnectViewModel, enabled: Boolean) {
    val health by viewModel.health.collectAsStateWithLifecycle()
    if (!enabled) return
    if (health.maxAttempts == 0 && health.events.isEmpty()) return
    Surface(
        shape = RoundedCornerShape(SvRadius.card),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SvSpacing.card),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.health_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            HealthRow(
                label = stringResource(R.string.health_server),
                value = health.serverName ?: health.serverTag ?: HEALTH_UNKNOWN,
            )
            if (health.maxAttempts > 0) {
                HealthRow(
                    label = stringResource(R.string.health_attempt),
                    value = stringResource(
                        R.string.health_attempt_value,
                        health.attempt,
                        health.maxAttempts,
                    ),
                )
            }
            HealthRow(
                label = stringResource(R.string.health_last_check),
                value = when (health.lastOk) {
                    true -> stringResource(
                        R.string.health_check_ok,
                        health.lastLatencyMs ?: 0L,
                    )

                    false -> stringResource(R.string.health_check_failed)
                    null -> stringResource(R.string.health_check_pending)
                },
            )
            health.mtu?.let { mtu ->
                HealthRow(
                    label = stringResource(R.string.health_mtu),
                    value = mtu.toString(),
                )
            }
            if (health.checks > 0 || health.failures > 0) {
                HealthRow(
                    label = stringResource(R.string.health_counters_label),
                    value = stringResource(
                        R.string.health_counters,
                        health.checks,
                        health.failures,
                    ),
                )
            }
            if (health.ipv6Probes > 0) {
                HealthRow(
                    label = stringResource(R.string.health_ipv6_label),
                    value = stringResource(
                        R.string.health_ipv6_counters,
                        health.ipv6Ok,
                        health.ipv6Probes,
                    ),
                )
            }
            // Probe internals (endpoint, TLS text, rx/tx counters) are not
            // shown here: the full log goes to the shareable diagnostics (D10).
        }
    }
}

@Composable
private fun HealthRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
            modifier = Modifier
                .padding(start = SvSpacing.md)
                .weight(1f),
        )
    }
}

/**
 * Leaf composable: traffic updates at 1 Hz without recomposing the screen.
 * The allowance line counts down with the live session counter, so the
 * remaining quota moves without polling the subscription.
 */
@Composable
private fun TrafficSection(
    viewModel: ConnectViewModel,
    traffic: SubscriptionTraffic?,
    hasSubscription: Boolean,
) {
    val speeds by viewModel.traffic.collectAsStateWithLifecycle()
    val statsError by viewModel.statsError.collectAsStateWithLifecycle()
    val sessionBytes by viewModel.sessionBytes.collectAsStateWithLifecycle()
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (hasSubscription || traffic != null) {
            SubscriptionTrafficInfo(
                traffic = traffic,
                sessionBytes = sessionBytes,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        TrafficRow(
            rxPerSecond = speeds.rxBytesPerSecond,
            txPerSecond = speeds.txBytesPerSecond,
            statsError = statsError != null,
        )
    }
}

@Composable
private fun TrafficRow(rxPerSecond: Double, txPerSecond: Double, statsError: Boolean) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth(),
    ) {
        // Wraps instead of overflowing at fontScale 200 %.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(
                SvSpacing.xl,
                Alignment.CenterHorizontally,
            ),
            verticalArrangement = Arrangement.spacedBy(SvSpacing.sm),
        ) {
            TrafficValue(
                label = stringResource(R.string.traffic_rx),
                bytesPerSecond = rxPerSecond,
                icon = Icons.Filled.KeyboardArrowDown,
            )
            TrafficValue(
                label = stringResource(R.string.traffic_tx),
                bytesPerSecond = txPerSecond,
                icon = Icons.Filled.KeyboardArrowUp,
            )
        }
        if (statsError) {
            Text(
                text = stringResource(R.string.stats_unavailable),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun TrafficValue(label: String, bytesPerSecond: Double, icon: ImageVector) {
    // The rate eases to the new sample instead of jumping once per second.
    // This is a leaf: only the two number texts recompose per frame, and
    // tabular figures keep their width stable.
    val rate by animateFloatAsState(
        targetValue = bytesPerSecond.toFloat(),
        animationSpec = tween(durationMillis = 600, easing = LinearOutSlowInEasing),
        label = "trafficRate",
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        // Rate and label are one value; the arrow icon is decorative.
        modifier = Modifier.semantics(mergeDescendants = true) {},
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = Formatting.speed(rate.toDouble()),
                style = MaterialTheme.typography.titleMedium.tabular(),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LatencyRow(latencyMs: Long?) {
    val colors = LocalSvStatusColors.current
    val quality = latencyQuality(latencyMs)
    val dotColor = when (quality) {
        LatencyQuality.EXCELLENT -> colors.success
        LatencyQuality.GOOD -> colors.success
        LatencyQuality.MEDIUM -> colors.warning
        LatencyQuality.POOR -> MaterialTheme.colorScheme.error
        LatencyQuality.UNKNOWN -> colors.neutral
    }
    val text = latencyMs?.let { stringResource(R.string.latency_value, it) }
        ?: stringResource(R.string.latency_unavailable)
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
    ) {
        Row(
            // One announcement ("Задержка, 34 мс"): the dot is decorative and
            // the value text already carries the state.
            modifier = Modifier
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(dotColor, CircleShape),
            )
            Text(
                text = stringResource(R.string.latency_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.tabular(),
            )
        }
    }
}

/**
 * The quick picker owns its own ping/speed collection: it is only composed
 * while the sheet is open, so a ping result never recomposes the Connect page.
 */
@Composable
private fun QuickServerPickerHost(
    viewModel: ConnectViewModel,
    subscriptions: SubscriptionsState,
    onDismiss: () -> Unit,
    onOpenSubscriptions: () -> Unit,
) {
    val pings by viewModel.pings.collectAsStateWithLifecycle()
    val speeds by viewModel.speeds.collectAsStateWithLifecycle()
    // Opening the picker measures every server of the active subscription so
    // the rating column is real data instead of «Нет данных» for 48 of 49
    // rows. Results stream in server by server; leaving the sheet keeps them
    // for the Connect chip and the Servers tab.
    LaunchedEffect(Unit) { viewModel.testPing() }
    QuickServerPickerSheet(
        visible = true,
        subscriptions = subscriptions,
        activeId = subscriptions.active?.id,
        pings = pings,
        speeds = speeds,
        onDismiss = onDismiss,
        // The sheet emits the selection haptic itself.
        onSelectServer = { id, tag ->
            viewModel.activateServer(id, tag)
            onDismiss()
        },
        onOpenSubscriptions = onOpenSubscriptions,
    )
}

@StringRes
private fun connectButtonNameRes(action: ConnectAction): Int = when (action) {
    ConnectAction.CONNECT -> R.string.connect_button_cd_connect
    ConnectAction.CANCEL -> R.string.connect_button_cd_cancel
    ConnectAction.DISCONNECT -> R.string.connect_button_cd_disconnect
    ConnectAction.RETRY -> R.string.connect_button_cd_retry
}

@StringRes
private fun statusLabelRes(status: VpnStatus): Int = when (status) {
    VpnStatus.DISCONNECTED -> R.string.status_disconnected
    VpnStatus.CONNECTING -> R.string.status_connecting
    VpnStatus.CHECKING -> R.string.status_checking
    VpnStatus.CONNECTED -> R.string.status_connected
    VpnStatus.ERROR -> R.string.status_error
}

@StringRes
private fun statusHintRes(status: VpnStatus): Int = when (status) {
    VpnStatus.DISCONNECTED -> R.string.status_hint_disconnected
    VpnStatus.CONNECTING -> R.string.status_hint_connecting
    VpnStatus.CHECKING -> R.string.status_hint_checking
    VpnStatus.CONNECTED -> R.string.status_hint_connected
    VpnStatus.ERROR -> R.string.status_hint_error
}

/** Diameter of the connect orb: large enough to be the screen's anchor, small
 *  enough to leave the status pill and the action label visible on 320 dp. */
private val ORB_SIZE = 208.dp
private val ORB_ICON = 44.dp

/** Stats poll: 1 Hz, under the 2 Hz UI cap (§5.5). */
private const val STATS_POLL_MS = 1_000L
private const val HEALTH_UNKNOWN = "—"

package su.svwin.ui.servers

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import su.svwin.R
import su.svwin.data.ServerWhitelist
import su.svwin.data.SubscriptionRecord
import su.svwin.data.SubscriptionState
import su.svwin.data.SubscriptionsState
import su.svwin.data.whitelistMarkers
import su.svwin.ui.components.SvEmptyState
import su.svwin.ui.components.SvErrorBanner
import su.svwin.ui.components.SvInlineEmpty
import su.svwin.ui.components.SvPrimaryButton
import su.svwin.ui.components.SvSectionTitle
import su.svwin.ui.components.SvServerSkeletonList
import su.svwin.ui.components.disclosureRotation
import su.svwin.ui.subscriptions.SubscriptionCard
import su.svwin.ui.subscriptions.SubscriptionImportWizard
import su.svwin.ui.theme.SvRadius
import su.svwin.ui.theme.SvSize
import su.svwin.ui.theme.SvSpacing

/**
 * Servers and subscriptions (§1.3): one card per saved
 * subscription with activate/refresh/delete, the servers of the active one
 * below (grouped, collapsible, pingable), and the add-subscription wizard.
 *
 * [onOpenConnect] is the navigation callback the wizard's «Подключиться»
 * uses; it defaults to a no-op so the screen stays previewable on its own.
 */
@Composable
fun ServersScreen(
    onOpenConnect: () -> Unit = {},
    viewModel: ServersViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val subscriptions by viewModel.subscriptions.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val importDialog by viewModel.importDialog.collectAsStateWithLifecycle()
    val exportDialog by viewModel.exportDialog.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val wizard by viewModel.importWizard.collectAsStateWithLifecycle()
    val refreshingIds by viewModel.refreshingIds.collectAsStateWithLifecycle()
    val subscriptionErrors by viewModel.subscriptionErrors.collectAsStateWithLifecycle()
    var removeTarget by remember { mutableStateOf<SubscriptionRecord?>(null) }

    // The 60 s re-measure ticker belongs to the ViewModel: it runs only while
    // the screen is STARTED, stops in the background, and is cancelled when
    // the tab leaves the composition. ON_START/ON_STOP also covers a dialog
    // on top of a still-visible screen.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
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

    removeTarget?.let { target ->
        val index = subscriptions.records.indexOfFirst { it.id == target.id }
        SubscriptionDeleteDialog(
            name = target.title ?: stringResource(
                R.string.subscriptions_card_untitled,
                (index + 1).coerceAtLeast(1),
            ),
            onConfirm = {
                viewModel.removeSubscription(target.id)
                removeTarget = null
            },
            onDismiss = { removeTarget = null },
        )
    }
    exportDialog?.let { export ->
        ExportQrDialog(state = export, onDismiss = viewModel::dismissExportDialog)
    }

    SubscriptionImportWizard(
        state = wizard,
        onUrlChange = viewModel::onWizardUrlChange,
        onLoad = viewModel::loadWizardPreview,
        onRetry = viewModel::retryWizardPreview,
        onEditUrl = viewModel::editWizardUrl,
        onSave = viewModel::saveWizard,
        onScanQr = viewModel::openImportDialog,
        onOpenConnect = {
            viewModel.dismissImportWizard()
            onOpenConnect()
        },
        onDismiss = viewModel::dismissImportWizard,
    )
    // Composed after the wizard on purpose: the QR dialog is its own window
    // and must appear above the full-screen wizard.
    if (importDialog.visible) {
        ImportQrDialog(
            state = importDialog,
            onTextChange = viewModel::onImportTextChange,
            onImage = viewModel::onImportImage,
            onConfirm = viewModel::confirmImport,
            onDismiss = viewModel::dismissImportDialog,
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = SvSpacing.lg, top = SvSpacing.sm, end = SvSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.tab_servers),
                style = MaterialTheme.typography.headlineSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            IconButton(onClick = { viewModel.refresh() }, enabled = !loading) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = stringResource(R.string.servers_refresh),
                )
            }
            IconButton(onClick = { viewModel.openImportWizard() }) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.subscriptions_add),
                )
            }
            var menuExpanded by remember { mutableStateOf(false) }
            IconButton(onClick = { menuExpanded = true }) {
                Icon(
                    imageVector = Icons.Filled.MoreVert,
                    contentDescription = stringResource(R.string.qr_menu),
                )
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.import_action)) },
                    onClick = {
                        menuExpanded = false
                        viewModel.openImportDialog()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.export_action)) },
                    onClick = {
                        menuExpanded = false
                        viewModel.openExportDialog()
                    },
                )
            }
        }
        if (loading && state.loaded != null) {
            // A refresh of an already shown list: keep the content, add a thin
            // progress bar. The first load shows skeleton rows instead.
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        if (error != null) {
            SvErrorBanner(
                message = error.orEmpty(),
                onRetry = viewModel::refresh,
                onDismiss = viewModel::dismissError,
                modifier = Modifier.padding(
                    start = SvSpacing.lg,
                    top = SvSpacing.sm,
                    end = SvSpacing.lg,
                ),
            )
        }
        if (state.storageError) {
            SvErrorBanner(
                message = stringResource(R.string.subscription_storage_read_error),
                modifier = Modifier.padding(
                    start = SvSpacing.lg,
                    top = SvSpacing.sm,
                    end = SvSpacing.lg,
                ),
            )
        }
        ServersContent(
            viewModel = viewModel,
            state = state,
            subscriptions = subscriptions,
            compact = settings.compactList,
            whitelistMarkers = remember(settings.whitelistMarker, settings.whitelistLastResort) {
                settings.whitelistMarkers()
            },
            loading = loading,
            refreshingIds = refreshingIds,
            subscriptionErrors = subscriptionErrors,
            onAdd = { viewModel.openImportWizard() },
            onActivate = viewModel::selectSubscription,
            onRefreshSubscription = viewModel::refreshSubscription,
            onDeleteSubscription = { removeTarget = it },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SubscriptionDeleteDialog(
    name: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.subscriptions_delete_title)) },
        text = { Text(stringResource(R.string.subscriptions_delete_body, name)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.subscriptions_delete_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.subscriptions_cancel))
            }
        },
    )
}

/**
 * Subscription cards plus the server list of the active subscription, with
 * its own ping state collection so ping updates do not recompose the
 * header/error area (§8.2).
 */
@Composable
private fun ServersContent(
    viewModel: ServersViewModel,
    state: SubscriptionState,
    subscriptions: SubscriptionsState,
    compact: Boolean,
    whitelistMarkers: List<String>,
    loading: Boolean,
    refreshingIds: Set<String>,
    subscriptionErrors: Map<String, String>,
    onAdd: () -> Unit,
    onActivate: (String) -> Unit,
    onRefreshSubscription: (String) -> Unit,
    onDeleteSubscription: (SubscriptionRecord) -> Unit,
    modifier: Modifier = Modifier,
) {
    // State, not value: rows read it through derivedStateOf, so one ping
    // result recomposes one chip instead of the whole list.
    val pings: State<Map<String, PingState>> = viewModel.pings.collectAsStateWithLifecycle()
    val speeds: State<Map<String, Double>> = ServerSpeedStore.speeds.collectAsStateWithLifecycle()
    val pingRunning by viewModel.pingRunning.collectAsStateWithLifecycle()
    val pingUnavailable by viewModel.pingUnavailable.collectAsStateWithLifecycle()
    val onlyAvailable by viewModel.onlyAvailable.collectAsStateWithLifecycle()
    val sortByPing by viewModel.sortByPing.collectAsStateWithLifecycle()
    val collapsedGroups by viewModel.collapsedGroups.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }

    DisposableEffect(viewModel) {
        onDispose { viewModel.cancelPing() }
    }

    val active = subscriptions.active
    val servers = state.selectableOutbounds
    LaunchedEffect(servers) { viewModel.testPingIfNeeded() }

    val pingOrdering = onlyAvailable || sortByPing
    val pingsForOrdering = if (pingOrdering) pings.value else emptyMap()
    val visible = remember(servers, pingsForOrdering, onlyAvailable, sortByPing, whitelistMarkers) {
        visibleServers(servers, pingsForOrdering, onlyAvailable, sortByPing, whitelistMarkers)
    }
    val searched = remember(visible, query) { searchServers(visible, query) }
    val searchActive = query.isNotBlank()
    val groups = remember(subscriptions.enabledRecords, searched) {
        val enabled = subscriptions.enabledRecords
        if (enabled.size <= 1) {
            ServerGroups.build(listOf(enabled.firstOrNull()?.title to searched))
        } else {
            enabled.mapNotNull { record ->
                val own = searched.filter { it.subscriptionId == record.id }
                if (own.isEmpty()) {
                    null
                } else {
                    ServerGroup(title = record.title, servers = own, id = record.id)
                }
            }
        }
    }
    val keyedGroups = remember(groups) {
        groups.map { group -> group to keyedServers(group.servers) }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxWidth()
            .selectableGroup(),
        contentPadding = PaddingValues(
            start = SvSpacing.lg,
            end = SvSpacing.lg,
            bottom = SvSpacing.lg,
        ),
        verticalArrangement = Arrangement.spacedBy(SvSpacing.listItem),
    ) {
        if (subscriptions.records.isEmpty()) {
            item(key = "empty-subscriptions") {
                Column(verticalArrangement = Arrangement.spacedBy(SvSpacing.md)) {
                    SvEmptyState(
                        icon = Icons.AutoMirrored.Filled.List,
                        title = stringResource(R.string.subscriptions_empty_title),
                        body = stringResource(R.string.subscriptions_empty_body),
                    )
                    SvPrimaryButton(
                        text = stringResource(R.string.servers_add_subscription),
                        onClick = onAdd,
                        icon = Icons.Filled.Add,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        } else {
            items(
                items = subscriptions.records,
                key = { "sub:${it.id}" },
                contentType = { "subscription" },
            ) { record ->
                val index = subscriptions.records.indexOf(record)
                SubscriptionCard(
                    record = record,
                    index = index,
                    active = record.id == active?.id,
                    refreshing = record.id in refreshingIds,
                    error = subscriptionErrors[record.id],
                    onActivate = { onActivate(record.id) },
                    onRefresh = { onRefreshSubscription(record.id) },
                    onDelete = { onDeleteSubscription(record) },
                    onEnabledChange = { enabled -> viewModel.setEnabled(record.id, enabled) },
                )
            }
            if (subscriptions.records.size > 1) {
                item(key = "active-servers-title") {
                    SvSectionTitle(title = stringResource(R.string.subscriptions_active_servers))
                }
            }
        }
        if (servers.isNotEmpty()) {
            item(key = "search") {
                ServerSearchField(query = query, onQueryChange = { query = it })
            }
            item(key = "controls") {
                Column(verticalArrangement = Arrangement.spacedBy(SvSpacing.sm)) {
                    ServerPingControls(
                        pingRunning = pingRunning,
                        pingUnavailable = pingUnavailable,
                        onlyAvailable = onlyAvailable,
                        sortByPing = sortByPing,
                        onPing = viewModel::testPing,
                        onToggleOnlyAvailable = viewModel::toggleOnlyAvailable,
                        onToggleSortByPing = viewModel::toggleSortByPing,
                    )
                    if (pingUnavailable) PingUnavailableNotice()
                }
            }
        }
        when {
            loading && state.loaded == null && subscriptions.records.isNotEmpty() ->
                item(key = "skeleton") { SvServerSkeletonList() }

            subscriptions.records.isNotEmpty() && !subscriptions.hasEnabled -> item(key = "empty-enabled") {
                SvEmptyState(
                    icon = Icons.AutoMirrored.Filled.List,
                    title = stringResource(R.string.subscriptions_all_disabled_title),
                    body = stringResource(R.string.subscriptions_all_disabled_body),
                )
            }

            subscriptions.records.isNotEmpty() && servers.isEmpty() -> item(key = "empty-servers") {
                SvEmptyState(
                    icon = Icons.AutoMirrored.Filled.List,
                    title = stringResource(R.string.servers_empty_title),
                    body = stringResource(R.string.servers_empty_body),
                )
            }

            searchActive && searched.isEmpty() -> item(key = "search-empty") {
                SvInlineEmpty(
                    title = stringResource(R.string.servers_search_empty_title),
                    body = stringResource(R.string.servers_search_empty_body),
                    actionLabel = stringResource(R.string.servers_search_reset),
                    onAction = { query = "" },
                )
            }

            else -> {
                keyedGroups.forEach { (group, keyed) ->
                    item(key = "group:${group.key}") {
                        GroupHeader(
                            group = group,
                            collapsed = group.key in collapsedGroups,
                            onToggle = { viewModel.toggleGroup(group.key) },
                            // The active subscription card above already
                            // carries the name (D6).
                            showTitle = false,
                        )
                    }
                    if (group.key !in collapsedGroups) {
                        items(
                            items = keyed,
                            key = { it.key },
                            contentType = { "server" },
                        ) { keyedServer ->
                            val outbound = keyedServer.outbound
                            ServerRow(
                                outbound = outbound,
                                selected = state.isSelected(outbound),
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
            }
        }
        if (servers.isNotEmpty() && !searchActive && visible.isEmpty() && onlyAvailable) {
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
}

/** Search over the loaded server list; the query survives tab switches. */
@Composable
private fun ServerSearchField(query: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        shape = RoundedCornerShape(SvRadius.field),
        placeholder = {
            Text(
                text = stringResource(R.string.servers_search_hint),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
            )
        },
        trailingIcon = if (query.isEmpty()) {
            null
        } else {
            {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.servers_search_clear),
                    )
                }
            }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
    )
}

@Composable
private fun GroupHeader(
    group: ServerGroup,
    collapsed: Boolean,
    onToggle: () -> Unit,
    showTitle: Boolean = true,
) {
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
            .padding(horizontal = SvSpacing.xs, vertical = SvSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.KeyboardArrowDown,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.graphicsLayer { rotationZ = rotation },
        )
        if (showTitle) {
            SubscriptionTitle(
                title = group.title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = SvSpacing.sm),
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        Text(
            text = stringResource(R.string.subscription_meta_servers, group.servers.size),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

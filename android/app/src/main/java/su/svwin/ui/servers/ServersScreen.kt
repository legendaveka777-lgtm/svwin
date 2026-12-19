package su.svwin.ui.servers

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import su.svwin.R
import su.svwin.data.LoadedSubscription
import su.svwin.data.ServerWhitelist
import su.svwin.data.SubscriptionMeta
import su.svwin.data.SubscriptionState
import su.svwin.data.SubscriptionUrl
import su.svwin.data.toTraffic
import su.svwin.data.whitelistMarkers
import su.svwin.ui.components.SvCard
import su.svwin.ui.components.SvEmptyState
import su.svwin.ui.components.SvErrorBanner
import su.svwin.ui.components.SvInlineEmpty
import su.svwin.ui.components.SvServerSkeletonList
import su.svwin.ui.components.disclosureRotation
import su.svwin.ui.theme.SvRadius
import su.svwin.ui.theme.SvSize
import su.svwin.ui.theme.SvSpacing

/**
 * Server list from the loaded subscription (§1.3):
 * grouped by subscription with collapsible headers, Happ-like rows with flag,
 * protocol and ping, and the add/edit subscription dialog.
 */
@Composable
fun ServersScreen(viewModel: ServersViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val dialog by viewModel.dialog.collectAsStateWithLifecycle()
    val importDialog by viewModel.importDialog.collectAsStateWithLifecycle()
    val exportDialog by viewModel.exportDialog.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()

    if (dialog.visible) {
        SubscriptionDialog(
            state = dialog,
            onUrlChange = viewModel::onUrlChange,
            onLoad = viewModel::loadFromDialog,
            onSave = viewModel::saveDialog,
            onDismiss = viewModel::dismissDialog,
        )
    }
    if (importDialog.visible) {
        ImportQrDialog(
            state = importDialog,
            onTextChange = viewModel::onImportTextChange,
            onImage = viewModel::onImportImage,
            onConfirm = viewModel::confirmImport,
            onDismiss = viewModel::dismissImportDialog,
        )
    }
    exportDialog?.let { export ->
        ExportQrDialog(state = export, onDismiss = viewModel::dismissExportDialog)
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
            IconButton(onClick = viewModel::refresh, enabled = !loading) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = stringResource(R.string.servers_refresh),
                )
            }
            IconButton(onClick = viewModel::openDialog) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.servers_add_subscription),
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
            compact = settings.compactList,
            whitelistMarkers = remember(settings.whitelistMarker, settings.whitelistLastResort) {
                settings.whitelistMarkers()
            },
            loading = loading,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Server list with its own ping state collection, so ping updates do not
 * recompose the header/error area (§8.2).
 */
@Composable
private fun ServersContent(
    viewModel: ServersViewModel,
    state: SubscriptionState,
    compact: Boolean,
    whitelistMarkers: List<String>,
    loading: Boolean,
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

    val servers = state.selectableOutbounds
    LaunchedEffect(servers) { viewModel.testPingIfNeeded() }

    val pingOrdering = onlyAvailable || sortByPing
    val pingsForOrdering = if (pingOrdering) pings.value else emptyMap()
    val visible = remember(servers, pingsForOrdering, onlyAvailable, sortByPing, whitelistMarkers) {
        visibleServers(servers, pingsForOrdering, onlyAvailable, sortByPing, whitelistMarkers)
    }
    val searched = remember(visible, query) { searchServers(visible, query) }
    val searchActive = query.isNotBlank()
    val groups = remember(state.loaded?.meta?.title, searched) {
        ServerGroups.build(listOf(state.loaded?.meta?.title to searched))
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
        if (state.loaded != null) {
            item(key = "summary") { SubscriptionSummary(state) }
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
            loading && state.loaded == null -> item(key = "skeleton") {
                SvServerSkeletonList()
            }

            servers.isEmpty() -> item(key = "empty") {
                SvEmptyState(
                    icon = Icons.AutoMirrored.Filled.List,
                    title = stringResource(R.string.servers_empty_title),
                    body = stringResource(R.string.servers_empty_body),
                    actionLabel = stringResource(R.string.servers_add_subscription),
                    actionIcon = Icons.Filled.Add,
                    onAction = viewModel::openDialog,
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
                            showTitle = state.loaded == null,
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
                                selected = outbound.tag == state.selectedTag,
                                pings = pings,
                                compact = compact,
                                speeds = speeds,
                                whitelist = ServerWhitelist.matches(outbound, whitelistMarkers),
                                onClick = { viewModel.select(outbound.tag) },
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
            // The summary card above already carries the name: only the
            // collapse arrow and the count stay here (D6).
            Spacer(Modifier.weight(1f))
        }
        Text(
            text = stringResource(R.string.subscription_meta_servers, group.servers.size),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SubscriptionSummary(state: SubscriptionState) {
    val loaded = state.loaded ?: return
    var expanded by rememberSaveable { mutableStateOf(true) }
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMedium),
        label = "summaryArrow",
    )
    SvCard(verticalArrangement = Arrangement.spacedBy(SvSpacing.xs)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = SvSize.minTouch)
                .clickable(
                    onClickLabel = stringResource(
                        if (expanded) R.string.action_collapse else R.string.action_expand,
                    ),
                ) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
                Column(modifier = Modifier.weight(1f)) {
                    SubscriptionTitle(title = loaded.meta.title)
                    state.url?.let { url ->
                        Text(
                            text = SubscriptionUrl.mask(url),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(start = SvSpacing.sm)
                        .graphicsLayer { rotationZ = rotation },
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(SvSpacing.xs)) {
                    SubscriptionTrafficInfo(traffic = state.traffic)
                    state.updatedAt?.let { updatedAt ->
                        Text(
                            text = stringResource(
                                R.string.servers_updated_at,
                                formatDateTime(updatedAt),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val warnings = remember(loaded.warnings) {
                        SubscriptionWarnings.summarize(loaded.warnings)
                    }
                    warnings.shown.forEach { warning ->
                        Text(
                            text = warning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (warnings.hidden > 0) {
                        Text(
                            text = stringResource(
                                R.string.subscription_servers_more,
                                warnings.hidden,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
    }
}

@Composable
private fun SubscriptionDialog(
    state: SubscriptionDialogState,
    onUrlChange: (String) -> Unit,
    onLoad: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.subscription_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = state.url,
                    onValueChange = onUrlChange,
                    label = { Text(stringResource(R.string.subscription_url_label)) },
                    // No artificial length limit: provider URLs with long tokens
                    // must be pasteable and editable. A few lines keep the whole
                    // URL visible instead of scrolling it horizontally.
                    minLines = 2,
                    maxLines = 3,
                    enabled = !state.loading,
                    isError = state.error != null,
                    supportingText = {
                        // One line with ellipsis: a wrapped hint must not inflate
                        // the field at 200 % font.
                        Text(
                            text = state.error
                                ?: stringResource(R.string.subscription_url_hint),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (state.loading) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp))
                        Text(stringResource(R.string.subscription_loading))
                    }
                }
                state.preview?.let { SubscriptionPreviewContent(it.subscription) }
            }
        },
        confirmButton = {
            if (state.preview == null) {
                TextButton(onClick = onLoad, enabled = !state.loading) {
                    Text(stringResource(R.string.subscription_load))
                }
            } else {
                TextButton(onClick = onSave, enabled = !state.loading) {
                    Text(stringResource(R.string.subscription_done))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.subscription_cancel))
            }
        },
    )
}

@Composable
private fun UserinfoPreview(meta: SubscriptionMeta) {
    val userinfo = meta.userinfo ?: return
    SubscriptionTrafficInfo(traffic = userinfo.toTraffic())
}

@Composable
private fun SubscriptionPreviewContent(subscription: LoadedSubscription) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SubscriptionTitle(title = subscription.meta.title)
        Text(
            text = stringResource(
                R.string.subscription_meta_servers,
                subscription.outbounds.count { it.tag.isNotEmpty() },
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
        UserinfoPreview(subscription.meta)
        if (subscription.warnings.isNotEmpty()) {
            val warnings = remember(subscription.warnings) {
                SubscriptionWarnings.summarize(subscription.warnings)
            }
            // Collapsed by default: warnings can quote a whole provider
            // response and must not turn the dialog into a full-screen page (D1).
            CollapsibleSection(
                title = stringResource(
                    R.string.subscription_warnings_title,
                    subscription.warnings.size,
                ),
                initiallyExpanded = false,
            ) {
                warnings.shown.forEach { warning ->
                    Text(
                        text = warning,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (warnings.hidden > 0) {
                    Text(
                        text = stringResource(
                            R.string.subscription_servers_more,
                            warnings.hidden,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (subscription.outbounds.isNotEmpty()) {
            CollapsibleSection(
                title = stringResource(
                    R.string.subscription_servers_title,
                    subscription.outbounds.size,
                ),
                initiallyExpanded = false,
            ) {
                subscription.outbounds.take(PREVIEW_SERVERS).forEach { outbound ->
                    val display = ServerDisplayParser.parse(outbound)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ServerFlag(flag = display.flag)
                        Text(
                            text = display.name,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (subscription.outbounds.size > PREVIEW_SERVERS) {
                    Text(
                        text = stringResource(
                            R.string.subscription_servers_more,
                            subscription.outbounds.size - PREVIEW_SERVERS,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Header with an arrow; the body animates open/closed. */
@Composable
private fun CollapsibleSection(
    title: String,
    initiallyExpanded: Boolean,
    content: @Composable () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val rotation by animateFloatAsState(
        targetValue = disclosureRotation(!expanded),
        animationSpec = tween(durationMillis = 200),
        label = "sectionArrow",
    )
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = SvSize.minTouch)
                .clickable(
                    onClickLabel = stringResource(
                        if (expanded) R.string.action_collapse else R.string.action_expand,
                    ),
                ) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier
                    .size(SvSize.iconSmall)
                    .graphicsLayer { rotationZ = rotation },
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = SvSpacing.xs),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(SvSpacing.xxs)) {
                content()
            }
        }
    }
}

private const val PREVIEW_SERVERS = 8

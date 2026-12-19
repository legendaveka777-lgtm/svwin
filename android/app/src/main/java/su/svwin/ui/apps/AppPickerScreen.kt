package su.svwin.ui.apps

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import su.svwin.R
import su.svwin.data.RoutingMode
import su.svwin.ui.theme.SvRadius
import su.svwin.ui.theme.SvSpacing

/**
 * Per-app split-tunnel picker: installed apps with icons, a search field and
 * one switch per app, plus the routing mode (all / only selected / except
 * selected). The selection is shared with the settings screen and applied to
 * a running tunnel by rebuilding it.
 */
@Composable
fun AppPickerScreen(viewModel: AppPickerViewModel, onBack: () -> Unit) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val apps by viewModel.visibleApps.collectAsStateWithLifecycle()
    val scan by viewModel.scan.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val missing by viewModel.missing.collectAsStateWithLifecycle()
    val mode = settings.routingMode

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(
                    start = SvSpacing.sm,
                    top = SvSpacing.sm,
                    end = SvSpacing.lg,
                ),
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.apps_back),
                    )
                }
                Text(
                    text = stringResource(R.string.apps_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { heading() },
                )
            }
            ModeChips(mode = mode, onSelect = viewModel::setRoutingMode)
            OutlinedTextField(
                value = query,
                onValueChange = viewModel::setQuery,
                label = { Text(stringResource(R.string.apps_search)) },
                leadingIcon = {
                    Icon(imageVector = Icons.Filled.Search, contentDescription = null)
                },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SvSpacing.lg, vertical = SvSpacing.xs),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SvSpacing.lg, vertical = SvSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.apps_selected_count, settings.selectedApps.size),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = viewModel::selectAllVisible, enabled = apps.isNotEmpty()) {
                    Text(stringResource(R.string.apps_select_all))
                }
                TextButton(onClick = viewModel::clearVisible, enabled = apps.isNotEmpty()) {
                    Text(stringResource(R.string.apps_clear))
                }
            }
            if (mode == RoutingMode.ALL) {
                Text(
                    text = stringResource(R.string.apps_all_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = SvSpacing.lg),
                )
            }
            if (mode != RoutingMode.ALL && missing.isNotEmpty()) {
                MissingBanner(count = missing.size, onClear = viewModel::clearMissing)
            }
            HorizontalDivider()
            when (scan) {
                AppListState.Loading -> ScanMessage(
                    text = stringResource(R.string.apps_loading),
                    loading = true,
                )
                is AppListState.Failed -> ScanMessage(
                    text = stringResource(R.string.apps_scan_failed),
                    onRetry = viewModel::retryApps,
                )
                AppListState.Empty -> ScanMessage(
                    text = stringResource(R.string.apps_scan_empty),
                    onRetry = viewModel::retryApps,
                )
                is AppListState.Ready -> if (apps.isEmpty()) {
                    // The scan succeeded; nothing matches the search filter.
                    ScanMessage(text = stringResource(R.string.apps_empty))
                } else {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        items(apps, key = { it.packageName }) { app ->
                            AppRow(
                                app = app,
                                checked = app.packageName in settings.selectedApps,
                                onCheckedChange = { viewModel.toggle(app.packageName) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * One line of the app-list area: a spinner while scanning, otherwise the
 * reason and - when the scan can be repeated - a retry button.
 */
@Composable
private fun ScanMessage(
    text: String,
    loading: Boolean = false,
    onRetry: (() -> Unit)? = null,
) {
    Column(modifier = Modifier
        .fillMaxWidth()
        .padding(SvSpacing.lg)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (onRetry != null) {
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.apps_retry))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModeChips(mode: RoutingMode, onSelect: (RoutingMode) -> Unit) {
    val options = listOf(
        R.string.settings_routing_all to RoutingMode.ALL,
        R.string.settings_routing_selected to RoutingMode.SELECTED_APPS,
        R.string.settings_routing_except_selected to RoutingMode.EXCEPT_SELECTED,
    )
    FlowRow(
        modifier = Modifier.padding(horizontal = SvSpacing.lg),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { (labelRes, option) ->
            FilterChip(
                selected = mode == option,
                onClick = { onSelect(option) },
                label = { Text(stringResource(labelRes)) },
            )
        }
    }
}

@Composable
private fun MissingBanner(count: Int, onClear: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(SvRadius.card),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SvSpacing.lg, vertical = SvSpacing.xs),
    ) {
        Row(
            modifier = Modifier.padding(start = SvSpacing.lg, end = SvSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.apps_missing, count),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onClear) {
                Text(stringResource(R.string.apps_missing_clear))
            }
        }
    }
}

@Composable
private fun AppRow(
    app: InstalledApp,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange)
            .padding(horizontal = SvSpacing.lg, vertical = SvSpacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(app)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = app.label,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = app.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

/** Launcher icon of [app], decoded once per package; a plain circle if absent. */
@Composable
private fun AppIcon(app: InstalledApp) {
    val manager = LocalContext.current.packageManager
    val density = LocalDensity.current
    val bitmap = remember(app.packageName) {
        val size = with(density) { ICON_SIZE.roundToPx() }
        runCatching { manager.getApplicationIcon(app.packageName).toBitmap(size, size) }
            .getOrNull()
            ?.asImageBitmap()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            modifier = Modifier.size(ICON_SIZE),
        )
    } else {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.size(ICON_SIZE),
        ) {}
    }
}

private val ICON_SIZE = 32.dp

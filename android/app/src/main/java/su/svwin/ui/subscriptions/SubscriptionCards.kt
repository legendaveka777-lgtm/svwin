package su.svwin.ui.subscriptions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import su.svwin.R
import su.svwin.data.SubscriptionRecord
import su.svwin.data.toTraffic
import su.svwin.ui.components.SvCard
import su.svwin.ui.components.SvPill
import su.svwin.ui.components.SvSecondaryButton
import su.svwin.ui.motion.rememberSvHaptics
import su.svwin.ui.servers.SubscriptionTitle
import su.svwin.ui.servers.SubscriptionTrafficInfo
import su.svwin.ui.servers.formatDateTime
import su.svwin.ui.theme.SvSize
import su.svwin.ui.theme.SvSpacing

/**
 * One saved subscription (B05): provider title with a positional fallback,
 * «Активна» badge, allowance and the actions that manage the record.
 *
 * [index] is zero-based and only used for the «Подписка N» fallback.
 */
@Composable
fun SubscriptionCard(
    record: SubscriptionRecord,
    index: Int,
    active: Boolean,
    refreshing: Boolean,
    error: String?,
    onActivate: () -> Unit,
    onRefresh: () -> Unit,
    onDelete: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberSvHaptics()
    SvCard(
        modifier = modifier.alpha(if (record.enabled) 1f else DISABLED_ALPHA),
        verticalArrangement = Arrangement.spacedBy(SvSpacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                SubscriptionTitle(
                    title = record.title
                        ?: stringResource(R.string.subscriptions_card_untitled, index + 1),
                    maxLines = 2,
                )
            }
            if (active) {
                SvPill(
                    text = stringResource(R.string.subscriptions_card_active),
                    selected = true,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SvSpacing.sm),
        ) {
            Text(
                text = stringResource(R.string.subscriptions_card_enabled),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            // Material Switch already carries a 48 dp touch target.
            Switch(
                checked = record.enabled,
                onCheckedChange = { enabled ->
                    haptics.select()
                    onEnabledChange(enabled)
                },
            )
        }
        Text(
            text = stringResource(R.string.subscriptions_servers_count, record.serverCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SubscriptionTrafficInfo(
            traffic = record.traffic ?: record.loaded?.meta?.userinfo?.toTraffic(),
        )
        record.updatedAt?.let { updatedAt ->
            Text(
                text = stringResource(
                    R.string.subscriptions_card_updated,
                    formatDateTime(updatedAt),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        error?.let { message ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(SvSpacing.xs),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(SvSize.iconSmall),
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(SvSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!active && record.enabled) {
                SvSecondaryButton(
                    text = stringResource(R.string.subscriptions_activate),
                    onClick = onActivate,
                    icon = Icons.Filled.Check,
                    modifier = Modifier.weight(1f),
                )
            }
            IconButton(onClick = onRefresh, enabled = !refreshing) {
                if (refreshing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(SvSize.iconSmall),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.subscriptions_refresh),
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.subscriptions_delete),
                )
            }
        }
    }
}

/** Opacity of a card whose subscription is excluded from the shared list. */
private const val DISABLED_ALPHA = 0.55f

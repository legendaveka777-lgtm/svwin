package su.svwin.ui.connect

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import su.svwin.R
import su.svwin.data.SubscriptionOutbound
import su.svwin.data.SubscriptionRecord
import su.svwin.data.SubscriptionsState
import su.svwin.ui.components.SvChip
import su.svwin.ui.components.SvEmptyState
import su.svwin.ui.components.SvInlineEmpty
import su.svwin.ui.components.SvPressableScale
import su.svwin.ui.motion.SvMotion
import su.svwin.ui.motion.rememberSvHaptics
import su.svwin.ui.servers.PingChip
import su.svwin.ui.servers.PingState
import su.svwin.ui.servers.ServerDisplayParser
import su.svwin.ui.servers.ServerFlag
import su.svwin.ui.servers.ServerRating
import su.svwin.ui.servers.ServerRatingBadge
import su.svwin.ui.servers.ServerSelectedCheck
import su.svwin.ui.servers.ServerSpeedLabel
import su.svwin.ui.servers.animateServerItem
import su.svwin.ui.servers.keyedServers
import su.svwin.ui.servers.pickerSubscription
import su.svwin.ui.servers.pingStateFor
import su.svwin.ui.servers.ratingShowsPingDetails
import su.svwin.ui.servers.speedFor
import su.svwin.ui.theme.LocalSvAurora
import su.svwin.ui.theme.SvRadius
import su.svwin.ui.theme.SvSize
import su.svwin.ui.theme.SvSpacing

/**
 * B07 «Быстрый выбор»: an Aurora Glass bottom sheet over the Connect screen
 * that lists the servers of the active subscription and lets the user switch
 * between saved subscriptions without leaving the screen.
 *
 * A subscription chip only changes what the sheet shows; nothing is activated
 * until a server is picked, and then [onSelectServer] carries both ids and the
 * caller decides what to do with them. The sheet never reads the repository.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickServerPickerSheet(
    visible: Boolean,
    subscriptions: SubscriptionsState,
    activeId: String?,
    pings: Map<String, PingState>,
    speeds: Map<String, Double>,
    onDismiss: () -> Unit,
    onSelectServer: (subscriptionId: String, tag: String) -> Unit,
    onOpenSubscriptions: () -> Unit,
) {
    if (!visible) return
    val aurora = LocalSvAurora.current
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Never taller than 85 % of the window: the handle stays reachable and
    // the list scrolls inside instead of pushing the sheet off screen.
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.85f).dp

    // The chip tapped inside the sheet; `null` shows every enabled
    // subscription. Reset on every open so a previous visit never leaks its
    // choice.
    var pickedId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(visible) { if (visible) pickedId = null }

    val enabledRecords = subscriptions.enabledRecords
    val activeRecord = pickerSubscription(enabledRecords, activeId, subscriptions.activeId)
    val shownRecords = pickedId
        ?.takeIf { id -> enabledRecords.any { it.id == id } }
        ?.let { id -> enabledRecords.filter { it.id == id } }
        ?: enabledRecords
    // Unique lazy keys for duplicate tags: the record id prefixes the
    // per-subscription key, computed here because the LazyColumn content
    // block is not composable and cannot call remember itself.
    val keyedByRecord = remember(shownRecords) {
        shownRecords.map { record ->
            record to keyedServers(record.selectableOutbounds)
                .map { it.copy(key = "${record.id}#${it.key}") }
        }
    }
    // The pick is a choice, not a press: one select tick, no matter which
    // caller opened the sheet.
    val haptics = rememberSvHaptics()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainerLow,
        contentColor = scheme.onSurface,
        dragHandle = {
            BottomSheetDefaults.DragHandle(color = aurora.auroraCyan.copy(alpha = 0.55f))
        },
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight),
            contentPadding = PaddingValues(
                start = SvSpacing.lg,
                end = SvSpacing.lg,
                bottom = SvSpacing.lg,
            ),
            verticalArrangement = Arrangement.spacedBy(SvSpacing.xs),
        ) {
            item(key = "header") {
                PickerHeader(
                    activeRecord = activeRecord,
                    activeIndex = activeRecord?.let { subscriptions.records.indexOf(it) } ?: -1,
                    onDismiss = onDismiss,
                )
            }
            if (enabledRecords.size > 1) {
                item(key = "subscriptions") {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(SvSpacing.sm),
                        contentPadding = PaddingValues(vertical = SvSpacing.sm),
                    ) {
                        item(key = "all") {
                            SvChip(
                                text = stringResource(R.string.quick_picker_all_subscriptions),
                                selected = pickedId == null,
                                onClick = { pickedId = null },
                            )
                        }
                        itemsIndexed(enabledRecords, key = { _, item -> item.id }) { index, item ->
                            SvChip(
                                text = subscriptionLabel(item, index),
                                selected = item.id == pickedId,
                                onClick = {
                                    pickedId = if (pickedId == item.id) null else item.id
                                },
                            )
                        }
                    }
                }
            }
            if (subscriptions.records.isEmpty()) {
                item(key = "empty") {
                    SvEmptyState(
                        icon = Icons.Filled.Add,
                        title = stringResource(R.string.quick_picker_empty_title),
                        body = stringResource(R.string.quick_picker_empty_body),
                        actionLabel = stringResource(R.string.quick_picker_add_subscription),
                        actionIcon = Icons.Filled.Add,
                        onAction = {
                            onOpenSubscriptions()
                            onDismiss()
                        },
                    )
                }
            } else if (enabledRecords.isEmpty()) {
                item(key = "no-enabled") {
                    SvInlineEmpty(
                        title = stringResource(R.string.quick_picker_no_enabled_title),
                        body = stringResource(R.string.quick_picker_no_enabled_body),
                        actionLabel = stringResource(R.string.quick_picker_manage_subscriptions),
                        onAction = {
                            onOpenSubscriptions()
                            onDismiss()
                        },
                    )
                }
            } else if (keyedByRecord.all { it.second.isEmpty() }) {
                item(key = "no-servers") {
                    SvInlineEmpty(
                        title = stringResource(R.string.quick_picker_no_servers_title),
                        body = stringResource(R.string.quick_picker_no_servers_body),
                        actionLabel = stringResource(R.string.quick_picker_add_subscription),
                        onAction = {
                            onOpenSubscriptions()
                            onDismiss()
                        },
                    )
                }
            } else {
                keyedByRecord.forEach { (record, keyed) ->
                    if (keyed.isEmpty()) return@forEach
                    if (shownRecords.size > 1) {
                        item(key = "group:${record.id}") {
                            Text(
                                text = record.title ?: stringResource(
                                    R.string.quick_picker_subscription_fallback,
                                    enabledRecords.indexOf(record) + 1,
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(
                                    top = SvSpacing.sm,
                                    start = SvSpacing.xs,
                                ),
                            )
                        }
                    }
                    items(items = keyed, key = { it.key }, contentType = { "server" }) { keyedServer ->
                        val outbound = keyedServer.outbound
                        QuickServerRow(
                            outbound = outbound,
                            isSelected = outbound.tag == record.selectedTag,
                            ping = pingStateFor(outbound, pings),
                            speedMbps = speedFor(outbound, speeds),
                            onClick = {
                                haptics.select()
                                onSelectServer(record.id, outbound.tag)
                                onDismiss()
                            },
                            // Rows reorder when the list changes subscription or
                            // when results arrive; the same spring as the Servers
                            // list keeps the move continuous instead of a jump.
                            modifier = animateServerItem(),
                        )
                    }
                }
            }
            item(key = "add") {
                SvPressableScale(
                    onClick = {
                        onOpenSubscriptions()
                        onDismiss()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = SvSpacing.xs),
                    contentPadding = PaddingValues(
                        horizontal = SvSpacing.md,
                        vertical = SvSpacing.sm,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        modifier = Modifier.size(SvSize.icon),
                    )
                    Text(
                        text = stringResource(R.string.quick_picker_add_subscription),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Title, close button and the badge of the subscription that is active. */
@Composable
private fun PickerHeader(
    activeRecord: SubscriptionRecord?,
    activeIndex: Int,
    onDismiss: () -> Unit,
) {
    val aurora = LocalSvAurora.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.quick_picker_title),
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.quick_picker_close),
                )
            }
        }
        if (activeRecord != null && activeIndex >= 0) {
            Surface(
                shape = CircleShape,
                color = aurora.auroraLime.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, aurora.auroraLime.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = SvSpacing.xs),
            ) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = SvSpacing.md,
                        vertical = SvSpacing.xs,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SvSpacing.xs),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = aurora.auroraLime,
                        modifier = Modifier.size(SvSize.iconSmall),
                    )
                    Text(
                        text = stringResource(
                            R.string.quick_picker_active,
                            subscriptionLabel(activeRecord, activeIndex),
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Provider title, or the numbered placeholder when the subscription has none. */
@Composable
private fun subscriptionLabel(record: SubscriptionRecord, index: Int): String =
    record.title ?: stringResource(R.string.quick_picker_subscription_fallback, index + 1)

/**
 * One server of the quick picker: flag, name, speed, latency chip and a lime
 * check on the selected row. Press scale, ripple and the haptic tap come from
 * [SvPressableScale]; the highlight springs instead of jumping.
 */
@Composable
private fun QuickServerRow(
    outbound: SubscriptionOutbound,
    isSelected: Boolean,
    ping: PingState,
    speedMbps: Double?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val aurora = LocalSvAurora.current
    val display = remember(
        outbound.tag,
        outbound.name,
        outbound.protocol,
        outbound.raw?.optString("name"),
    ) { ServerDisplayParser.parse(outbound) }
    val rating = remember(ping, speedMbps) { ServerRating.compute(ping, speedMbps) }
    val container by animateColorAsState(
        targetValue = if (isSelected) aurora.auroraLime.copy(alpha = 0.14f) else aurora.glassFill,
        animationSpec = effectSpring(),
        label = "quickServerContainer",
    )
    val border by animateColorAsState(
        targetValue = if (isSelected) {
            aurora.auroraLime.copy(alpha = 0.65f)
        } else {
            aurora.glassBorder
        },
        animationSpec = effectSpring(),
        label = "quickServerBorder",
    )
    SvPressableScale(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .semantics { this.selected = isSelected },
        shape = RoundedCornerShape(SvRadius.field),
        containerColor = container,
        border = BorderStroke(1.dp, border),
        contentPadding = PaddingValues(
            horizontal = SvSpacing.md,
            vertical = SvSpacing.sm,
        ),
    ) {
        ServerFlag(flag = display.flag)
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = SvSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(SvSpacing.xxs),
        ) {
            // FlowRow, not Row: a long name keeps its line at 320 dp /
            // fontScale 200 % and the grade wraps under it.
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(SvSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(SvSpacing.xxs),
            ) {
                Text(
                    text = display.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                ServerRatingBadge(rating = rating, ping = ping)
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(SvSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(SvSpacing.xxs),
            ) {
                if (ratingShowsPingDetails(ping)) PingChip(state = ping)
                if (speedMbps != null) {
                    ServerSpeedLabel(mbps = speedMbps)
                }
            }
        }
        ServerSelectedCheck(selected = isSelected)
    }
}

/** [SvMotion]'s effect feel, typed for color animations (its specs are Float-only). */
private fun <T> effectSpring(): SpringSpec<T> = spring(
    dampingRatio = SvMotion.effectsDefault.dampingRatio,
    stiffness = SvMotion.effectsDefault.stiffness,
)

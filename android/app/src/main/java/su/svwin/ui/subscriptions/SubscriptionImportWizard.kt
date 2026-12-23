package su.svwin.ui.subscriptions

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import su.svwin.R
import su.svwin.data.SubscriptionMeta
import su.svwin.data.toTraffic
import su.svwin.ui.components.SvCard
import su.svwin.ui.components.SvPrimaryButton
import su.svwin.ui.components.SvSecondaryButton
import su.svwin.ui.components.SvStepProgress
import su.svwin.ui.motion.SvMotion
import su.svwin.ui.motion.rememberReducedMotion
import su.svwin.ui.motion.rememberSvHaptics
import su.svwin.ui.motion.withReducedMotion
import su.svwin.ui.servers.SubscriptionTitle
import su.svwin.ui.servers.SubscriptionTrafficInfo
import su.svwin.ui.servers.SubscriptionWarnings
import su.svwin.ui.theme.SvSize
import su.svwin.ui.theme.SvSpacing

/**
 * Full-screen add-subscription wizard (B05): URL → review → done.
 *
 * Every step keeps its primary action at least 56 dp tall, the content is
 * scrollable so 320 dp / fontScale 200 % never clips it, and Back walks the
 * steps instead of leaving the app.
 */
@Composable
fun SubscriptionImportWizard(
    state: SubscriptionImportState,
    onUrlChange: (String) -> Unit,
    onLoad: () -> Unit,
    onRetry: () -> Unit,
    onEditUrl: () -> Unit,
    onSave: () -> Unit,
    onScanQr: () -> Unit,
    onOpenConnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!state.visible) return
    val haptics = rememberSvHaptics()
    LaunchedEffect(state.step) {
        if (state.step == SubscriptionImportStep.DONE) haptics.success() else haptics.select()
    }
    LaunchedEffect(state.error) {
        if (state.error != null) haptics.error()
    }
    BackHandler(enabled = !state.loading) {
        when (state.step) {
            SubscriptionImportStep.REVIEW -> onEditUrl()
            SubscriptionImportStep.URL, SubscriptionImportStep.DONE -> onDismiss()
        }
    }

    Dialog(
        onDismissRequest = { if (!state.loading) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .imePadding()
                    .padding(horizontal = SvSpacing.lg, vertical = SvSpacing.md),
                verticalArrangement = Arrangement.spacedBy(SvSpacing.lg),
            ) {
                WizardHeader(loading = state.loading, onDismiss = onDismiss)
                SvStepProgress(
                    step = state.stepNumber,
                    total = 3,
                    labels = listOf(
                        stringResource(R.string.subscriptions_step_url),
                        stringResource(R.string.subscriptions_step_review),
                        stringResource(R.string.subscriptions_step_done),
                    ),
                )
                AnimatedContent(
                    targetState = state.step,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    transitionSpec = {
                        val forward = targetState.ordinal >= initialState.ordinal
                        val spec = tween<IntOffset>(durationMillis = 250)
                        val enter = slideInHorizontally(animationSpec = spec) { width ->
                            if (forward) width else -width
                        } + fadeIn()
                        val exit = slideOutHorizontally(animationSpec = spec) { width ->
                            if (forward) -width else width
                        } + fadeOut()
                        enter togetherWith exit
                    },
                    label = "importWizardStep",
                ) { step ->
                    when (step) {
                        SubscriptionImportStep.URL -> UrlStep(
                            state = state,
                            onUrlChange = onUrlChange,
                            onLoad = onLoad,
                            onScanQr = onScanQr,
                        )

                        SubscriptionImportStep.REVIEW -> ReviewStep(
                            state = state,
                            onSave = onSave,
                            onRetry = onRetry,
                            onEditUrl = onEditUrl,
                        )

                        SubscriptionImportStep.DONE -> DoneStep(
                            state = state,
                            onOpenConnect = onOpenConnect,
                            onDismiss = onDismiss,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WizardHeader(loading: Boolean, onDismiss: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.subscriptions_wizard_title),
            style = MaterialTheme.typography.headlineSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )
        IconButton(onClick = onDismiss, enabled = !loading) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = stringResource(R.string.subscriptions_close),
            )
        }
    }
}

@Composable
private fun UrlStep(
    state: SubscriptionImportState,
    onUrlChange: (String) -> Unit,
    onLoad: () -> Unit,
    onScanQr: () -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(SvSpacing.md),
        ) {
            Text(
                text = stringResource(R.string.subscriptions_url_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = state.url,
                onValueChange = onUrlChange,
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.loading,
                label = { Text(stringResource(R.string.subscriptions_url_label)) },
                minLines = 2,
                maxLines = 4,
                isError = state.error != null,
                supportingText = {
                    Text(
                        text = state.error ?: stringResource(R.string.subscriptions_url_hint),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(SvSpacing.xs)) {
                TextButton(
                    enabled = !state.loading,
                    onClick = { pasteFromClipboard(context)?.let(onUrlChange) },
                ) {
                    Text(stringResource(R.string.subscriptions_paste))
                }
                TextButton(enabled = !state.loading, onClick = onScanQr) {
                    Text(stringResource(R.string.subscriptions_scan_qr))
                }
            }
            if (state.loading) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SvSpacing.sm),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                    Text(stringResource(R.string.subscriptions_loading))
                }
            }
        }
        Spacer(Modifier.height(SvSpacing.md))
        SvPrimaryButton(
            text = stringResource(R.string.subscriptions_next),
            onClick = onLoad,
            enabled = !state.loading && state.url.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ReviewStep(
    state: SubscriptionImportState,
    onSave: () -> Unit,
    onRetry: () -> Unit,
    onEditUrl: () -> Unit,
) {
    val preview = state.preview
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(SvSpacing.md),
        ) {
            if (preview != null) {
                PreviewCard(
                    title = preview.subscription.meta.title,
                    serverCount = preview.subscription.outbounds.count { it.tag.isNotEmpty() },
                    meta = preview.subscription.meta,
                    warnings = preview.subscription.warnings,
                )
            }
            if (state.loading) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SvSpacing.sm),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                    Text(stringResource(R.string.subscriptions_checking))
                }
            }
            state.error?.let { error ->
                ErrorNote(message = error)
            }
        }
        Spacer(Modifier.height(SvSpacing.md))
        Column(verticalArrangement = Arrangement.spacedBy(SvSpacing.sm)) {
            if (state.error != null) {
                SvPrimaryButton(
                    text = stringResource(R.string.subscriptions_retry),
                    onClick = onRetry,
                    enabled = !state.loading,
                    icon = Icons.Filled.Refresh,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                SvPrimaryButton(
                    text = stringResource(R.string.subscriptions_save),
                    onClick = onSave,
                    enabled = !state.loading && preview != null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            SvSecondaryButton(
                text = stringResource(R.string.subscriptions_change_url),
                onClick = onEditUrl,
                enabled = !state.loading,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PreviewCard(
    title: String?,
    serverCount: Int,
    meta: SubscriptionMeta,
    warnings: List<String>,
) {
    SvCard(verticalArrangement = Arrangement.spacedBy(SvSpacing.xs)) {
        SubscriptionTitle(title = title, maxLines = 2)
        Text(
            text = stringResource(R.string.subscriptions_servers_count, serverCount),
            style = MaterialTheme.typography.bodyMedium,
        )
        SubscriptionTrafficInfo(traffic = meta.userinfo?.toTraffic())
        if (warnings.isNotEmpty()) {
            val summary = remember(warnings) { SubscriptionWarnings.summarize(warnings) }
            summary.shown.forEach { warning ->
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
                        text = warning,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (summary.hidden > 0) {
                Text(
                    text = stringResource(R.string.subscriptions_warnings_more, summary.hidden),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ErrorNote(message: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(SvSpacing.sm),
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
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun DoneStep(
    state: SubscriptionImportState,
    onOpenConnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    val reducedMotion = rememberReducedMotion()
    val scale by animateFloatAsState(
        targetValue = 1f,
        animationSpec = SvMotion.spatialSlow.withReducedMotion(reducedMotion),
        label = "importDoneScale",
    )
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(SvSpacing.md),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
            ) {
                Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(SvSize.iconLarge),
                    )
                }
            }
            SubscriptionTitle(
                title = state.savedTitle,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(
                    R.string.subscriptions_done_body,
                    state.savedServerCount,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(SvSpacing.md))
        Column(verticalArrangement = Arrangement.spacedBy(SvSpacing.sm)) {
            SvPrimaryButton(
                text = stringResource(R.string.subscriptions_connect),
                onClick = onOpenConnect,
                modifier = Modifier.fillMaxWidth(),
            )
            SvSecondaryButton(
                text = stringResource(R.string.subscriptions_to_list),
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** Clipboard text, or `null` when the clipboard is empty or unavailable. */
private fun pasteFromClipboard(context: Context): String? = try {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = clipboard?.primaryClip
    if (clip == null || clip.itemCount == 0) {
        null
    } else {
        clip.getItemAt(0).coerceToText(context)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }
} catch (_: Throwable) {
    // A restricted profile or a clipboard without text: nothing to paste.
    null
}

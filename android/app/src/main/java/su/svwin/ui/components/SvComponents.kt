package su.svwin.ui.components

import androidx.annotation.StringRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import su.svwin.R
import su.svwin.ui.motion.SvHaptics
import su.svwin.ui.motion.SvMotion
import su.svwin.ui.motion.rememberReducedMotion
import su.svwin.ui.motion.rememberSvHaptics
import su.svwin.ui.motion.withReducedMotion
import su.svwin.ui.theme.LocalSvAurora
import su.svwin.ui.theme.LocalSvBrand
import su.svwin.ui.theme.SvRadius
import su.svwin.ui.theme.SvSize
import su.svwin.ui.theme.SvSizes
import su.svwin.ui.theme.SvSpacing

/**
 * Snackbar host of the app shell. Screens post short, non-blocking feedback
 * (a denied permission, a saved setting) instead of failing silently.
 */
val LocalSnackbarHostState = staticCompositionLocalOf<SnackbarHostState?> { null }

/** Aurora Glass card: translucent ink/glass layers with a hairline rim. */
@Composable
fun SvCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(SvSpacing.card),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(SvSpacing.xs),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val brand = LocalSvBrand.current
    val clickModifier = if (onClick != null) {
        Modifier.clickable(onClick = onClick)
    } else {
        Modifier
    }
    Surface(
        shape = RoundedCornerShape(SvRadius.card),
        color = Color.Transparent,
        border = BorderStroke(1.dp, brand.glassBorder),
        modifier = modifier
            .fillMaxWidth()
            .then(clickModifier),
    ) {
        Box(
            modifier = Modifier.background(
                Brush.verticalGradient(
                    listOf(brand.glassHighlight, brand.glassFill, brand.glassShade),
                ),
            ),
        ) {
            Column(
                modifier = Modifier.padding(contentPadding),
                verticalArrangement = verticalArrangement,
                content = content,
            )
        }
    }
}

/** Section title with `heading()` semantics for TalkBack navigation. */
@Composable
fun SvSectionHeader(@StringRes titleRes: Int, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(titleRes),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(start = SvSpacing.lg, top = SvSpacing.lg, bottom = SvSpacing.xs)
            .semantics { heading() },
    )
}

/**
 * Empty state with one clear action: tonal icon circle, title, explanation
 * and an optional CTA button.
 */
@Composable
fun SvEmptyState(
    icon: ImageVector,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    actionIcon: ImageVector? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(SvSpacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
            Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(SvSize.iconLarge),
                )
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = SvSpacing.lg),
        )
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(top = SvSpacing.sm)
                .widthIn(max = 360.dp),
        )
        if (actionLabel != null && onAction != null) {
            Button(onClick = onAction, modifier = Modifier.padding(top = SvSpacing.lg)) {
                if (actionIcon != null) {
                    Icon(imageVector = actionIcon, contentDescription = null)
                    Box(modifier = Modifier.width(SvSpacing.sm))
                }
                Text(actionLabel)
            }
        }
    }
}

/**
 * Inline error banner: message plus optional retry/dismiss actions.
 *
 * Actions are on their own row so a long message at fontScale 200 % never
 * squeezes the text to a sliver.
 */
@Composable
fun SvErrorBanner(
    message: String,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Assertive },
    ) {
        Column(
            modifier = Modifier.padding(
                start = SvSpacing.lg,
                top = SvSpacing.sm,
                end = SvSpacing.xs,
                bottom = SvSpacing.xs,
            ),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = SvSpacing.sm, end = SvSpacing.sm),
                )
            }
            if (onRetry != null || onDismiss != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = SvSpacing.xs),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onRetry != null) {
                        TextButton(onClick = onRetry) {
                            Text(stringResource(R.string.error_banner_retry))
                        }
                    }
                    if (onDismiss != null) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.error_banner_dismiss),
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact empty state for a filter or search with no matches: a title, one
 * sentence and the action that clears the condition.
 */
@Composable
fun SvInlineEmpty(
    title: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = SvSpacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = SvSpacing.xs),
        )
        TextButton(onClick = onAction, modifier = Modifier.padding(top = SvSpacing.xs)) {
            Text(actionLabel)
        }
    }
}

/** Label/value row shared by About and Settings; long values wrap, never clip. */
@Composable
fun SvInfoRow(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    divider: Boolean = true,
) {
    Column(modifier = modifier.padding(horizontal = SvSpacing.lg, vertical = SvSpacing.md)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = SvSpacing.md),
            )
        }
        if (divider) HorizontalDivider(modifier = Modifier.padding(top = SvSpacing.md))
    }
}

/**
 * Rotation of a disclosure chevron: right when collapsed, down when open.
 * Mirrored in RTL, where "forward" points left.
 */
@Composable
fun disclosureRotation(collapsed: Boolean): Float {
    if (!collapsed) return 0f
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return if (rtl) 90f else -90f
}

/** Shimmering placeholder of one server row; hidden from accessibility. */
@Composable
fun SvServerSkeleton(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "skeleton")
    val alpha by transition.animateFloat(
        initialValue = 0.30f,
        targetValue = 0.65f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "skeletonAlpha",
    )
    val block = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = alpha)
    Surface(
        shape = RoundedCornerShape(SvRadius.card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = SvSpacing.md, vertical = SvSpacing.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(block),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = SvSpacing.md),
                verticalArrangement = Arrangement.spacedBy(SvSpacing.sm),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.55f)
                        .height(14.dp)
                        .clip(RoundedCornerShape(SvRadius.badge))
                        .background(block),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.35f)
                        .height(10.dp)
                        .clip(RoundedCornerShape(SvRadius.badge))
                        .background(block),
                )
            }
            Box(
                modifier = Modifier
                    .width(48.dp)
                    .height(20.dp)
                    .clip(RoundedCornerShape(SvRadius.chip))
                    .background(block),
            )
        }
    }
}

/** A short list of skeleton rows shown while the first subscription loads. */
@Composable
fun SvServerSkeletonList(modifier: Modifier = Modifier, rows: Int = 6) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics { hideFromAccessibility() },
        verticalArrangement = Arrangement.spacedBy(SvSpacing.listItem),
    ) {
        repeat(rows) { SvServerSkeleton() }
    }
}

// ---------------------------------------------------------------------------
// Aurora Glass component kit (UX v2 contract §2). Everything here is reusable
// from Connect (S2), the quick picker (S3) and the subscriptions flow (S5).
// ---------------------------------------------------------------------------

/** One soft aurora glow, painted as a radial gradient: no `blur`, cheap to draw. */
@Composable
private fun AuroraGlow(
    color: Color,
    centerX: Float,
    centerY: Float,
    radiusFactor: Float,
    alpha: Float,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(color.copy(alpha = alpha), Color.Transparent),
                        center = Offset(size.width * centerX, size.height * centerY),
                        radius = size.width.coerceAtLeast(size.height) * radiusFactor,
                    ),
                )
            },
    )
}

/**
 * Full-screen Aurora Glass backdrop: the brand ink/milk base plus two soft
 * glows. Content draws on top; put a Scaffold or a scrolling column inside.
 */
@Composable
fun AuroraBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val brand = LocalSvBrand.current
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(brand.heroStart, brand.heroEnd))),
    ) {
        AuroraGlow(
            color = brand.auroraViolet,
            centerX = 0.15f,
            centerY = 0.08f,
            radiusFactor = 0.8f,
            alpha = 0.22f,
        )
        AuroraGlow(
            color = brand.auroraCyan,
            centerX = 0.9f,
            centerY = 0.42f,
            radiusFactor = 0.65f,
            alpha = 0.14f,
        )
        content()
    }
}

/**
 * Interactive wrapper: shrinks slightly while pressed, keeps the theme ripple
 * and fires one haptic tap per accepted click.
 *
 * The row content is laid out inside [contentPadding]; the touch target is at
 * least [SvSizes.touchMin] tall whatever the content is. Use [containerColor]
 * (or a brush-free surface) for the background; the shape clips both.
 */
@Composable
fun SvPressableScale(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(SvRadius.field),
    containerColor: Color = Color.Transparent,
    contentColor: Color = LocalContentColor.current,
    border: BorderStroke? = null,
    contentPadding: PaddingValues = PaddingValues(
        horizontal = SvSpacing.lg,
        vertical = SvSpacing.sm,
    ),
    haptics: SvHaptics = rememberSvHaptics(),
    content: @Composable RowScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val reducedMotion = rememberReducedMotion()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) SvMotion.pressScale else 1f,
        animationSpec = SvMotion.spatialFast.withReducedMotion(reducedMotion),
        label = "svPressScale",
    )
    Box(
        modifier = modifier
            .heightIn(min = SvSizes.touchMin)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.38f
            }
            .clip(shape)
            .background(containerColor)
            .then(if (border != null) Modifier.border(border, shape) else Modifier)
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                onClick = {
                    haptics.tap()
                    onClick()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.padding(contentPadding),
            horizontalArrangement = Arrangement.spacedBy(
                SvSpacing.sm,
                Alignment.CenterHorizontally,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompositionLocalProvider(LocalContentColor provides contentColor) {
                content()
            }
        }
    }
}

/**
 * Filled primary action. Text stays on one line and ellipsizes; the label is
 * expected to be short. Height is at least [SvSizes.buttonHeight].
 */
@Composable
fun SvPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    SvPressableScale(
        onClick = onClick,
        modifier = modifier.heightIn(min = SvSizes.buttonHeight),
        enabled = enabled,
        shape = RoundedCornerShape(SvRadius.button),
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(SvSize.icon),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Tonal secondary action: same geometry as [SvPrimaryButton], quieter color,
 * glass rim. Height is at least [SvSizes.buttonHeight].
 */
@Composable
fun SvSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    SvPressableScale(
        onClick = onClick,
        modifier = modifier.heightIn(min = SvSizes.buttonHeight),
        enabled = enabled,
        shape = RoundedCornerShape(SvRadius.button),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, LocalSvAurora.current.glassBorder),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(SvSize.icon),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Compact status chip. Without [onClick] it is decoration (32 dp tall); with
 * one it becomes a real control and grows to the 48 dp touch target.
 */
@Composable
fun SvPill(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    leadingIcon: ImageVector? = null,
    onClick: (() -> Unit)? = null,
) {
    val aurora = LocalSvAurora.current
    val haptics = rememberSvHaptics()
    val interactionSource = remember { MutableInteractionSource() }
    val container = if (selected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = if (selected) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = modifier
            .heightIn(min = if (onClick != null) SvSizes.touchMin else 32.dp)
            .clip(CircleShape)
            .background(container)
            .then(
                if (selected) {
                    Modifier.border(1.dp, aurora.auroraLime.copy(alpha = 0.6f), CircleShape)
                } else {
                    Modifier
                },
            )
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = LocalIndication.current,
                    ) {
                        haptics.select()
                        onClick()
                    }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = SvSpacing.md, vertical = SvSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SvSpacing.xs),
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(SvSize.iconSmall),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Alias of [SvPill] with the more common name for a selectable chip. */
@Composable
fun SvChip(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    leadingIcon: ImageVector? = null,
    onClick: (() -> Unit)? = null,
) {
    SvPill(
        text = text,
        modifier = modifier,
        selected = selected,
        leadingIcon = leadingIcon,
        onClick = onClick,
    )
}

/**
 * Wizard progress: one segment per step plus the current step's label.
 *
 * Only the current label is shown, ellipsized on one line: at 320 dp and
 * fontScale 200 % a row of all labels would be unreadable anyway. The bar
 * itself exposes [ProgressBarRangeInfo] to TalkBack.
 */
@Composable
fun SvStepProgress(
    step: Int,
    total: Int,
    labels: List<String>,
    modifier: Modifier = Modifier,
) {
    val safeTotal = total.coerceAtLeast(1)
    val safeStep = step.coerceIn(0, safeTotal)
    val currentLabel = labels.getOrNull(safeStep - 1)
    val progressText = stringResource(R.string.design_step_progress, safeStep, safeTotal)
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(SvSpacing.sm),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        current = safeStep.toFloat(),
                        range = 0f..safeTotal.toFloat(),
                        steps = safeTotal,
                    )
                },
            horizontalArrangement = Arrangement.spacedBy(SvSpacing.xs),
        ) {
            repeat(safeTotal) { index ->
                val reached = index < safeStep
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(CircleShape)
                        .background(
                            if (reached) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                        ),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(SvSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = progressText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            if (!currentLabel.isNullOrBlank()) {
                Text(
                    text = currentLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * Section heading with optional subtitle and a trailing slot (a "See all"
 * button, a count badge). Long titles wrap to two lines, then ellipsize.
 */
@Composable
fun SvSectionTitle(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = SvSpacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SvSpacing.sm),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            if (trailing != null) {
                trailing()
            }
        }
        if (subtitle != null) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = SvSpacing.xxs),
            )
        }
    }
}

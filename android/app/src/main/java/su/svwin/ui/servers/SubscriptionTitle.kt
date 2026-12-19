package su.svwin.ui.servers

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import su.svwin.R

/**
 * Title of a subscription, or a placeholder: «Без названия» in italic gray,
 * so a missing name never reads as a real one (D8).
 */
@Composable
fun SubscriptionTitle(
    title: String?,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.titleMedium,
    color: Color = Color.Unspecified,
    maxLines: Int = 1,
) {
    val name = subscriptionTitle(title)
    Text(
        text = name ?: stringResource(R.string.servers_subscription_untitled),
        style = style,
        color = if (name == null) MaterialTheme.colorScheme.onSurfaceVariant else color,
        fontStyle = if (name == null) FontStyle.Italic else null,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

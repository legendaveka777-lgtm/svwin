package su.svwin.ui.servers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import su.svwin.R
import su.svwin.data.SubscriptionTraffic
import su.svwin.ui.theme.tabular

/**
 * Remaining allowance, progress bar and expiry of a subscription
 * (§1.4).
 *
 * [sessionBytes] is the live rx+tx counter of the current tunnel: the provider
 * counters are a snapshot from the last subscription save, so bytes used
 * afterwards are added on top instead of refreshing the subscription every
 * second. Missing data renders as «—» instead of a made-up zero.
 */
@Composable
internal fun SubscriptionTrafficInfo(
    traffic: SubscriptionTraffic?,
    modifier: Modifier = Modifier,
    sessionBytes: Long = 0,
    nowEpochSeconds: Long = System.currentTimeMillis() / 1000,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (traffic == null) {
            TrafficUnknown()
            return@Column
        }
        if (traffic.unlimited) {
            Text(
                text = stringResource(R.string.servers_unlimited),
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            TrafficRemaining(traffic = traffic, sessionBytes = sessionBytes)
            traffic.usedFractionAfter(sessionBytes)?.let { fraction ->
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = if (fraction >= NEAR_LIMIT) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                )
            }
        }
        TrafficExpiry(traffic = traffic, nowEpochSeconds = nowEpochSeconds)
    }
}

@Composable
private fun TrafficRemaining(traffic: SubscriptionTraffic, sessionBytes: Long) {
    val total = traffic.totalBytes
    val remaining = traffic.remainingAfter(sessionBytes)
    when {
        total == null || remaining == null -> TrafficUnknown()
        remaining == 0L -> Text(
            text = stringResource(R.string.servers_userinfo_exhausted),
            style = MaterialTheme.typography.bodySmall.tabular(),
            color = MaterialTheme.colorScheme.error,
        )
        else -> Text(
            text = stringResource(
                R.string.servers_userinfo_traffic,
                TrafficFormatting.bytes(remaining),
                TrafficFormatting.bytes(total),
            ),
            style = MaterialTheme.typography.bodySmall.tabular(),
        )
    }
}

@Composable
private fun TrafficExpiry(traffic: SubscriptionTraffic, nowEpochSeconds: Long) {
    val expire = traffic.expireEpochSeconds
    when {
        expire == null || expire <= 0 -> Text(
            text = stringResource(R.string.servers_userinfo_expire_unknown),
            style = MaterialTheme.typography.bodySmall.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        traffic.isExpired(nowEpochSeconds) -> Text(
            text = stringResource(R.string.servers_userinfo_expired, formatDate(expire)),
            style = MaterialTheme.typography.bodySmall.tabular(),
            color = MaterialTheme.colorScheme.error,
        )
        else -> Text(
            text = stringResource(R.string.servers_userinfo_expire, formatDate(expire)),
            style = MaterialTheme.typography.bodySmall.tabular(),
        )
    }
}

@Composable
private fun TrafficUnknown() {
    Text(
        text = stringResource(R.string.servers_userinfo_unknown),
        style = MaterialTheme.typography.bodySmall.tabular(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Progress from which the bar warns that the allowance is nearly used up. */
private const val NEAR_LIMIT = 0.9f

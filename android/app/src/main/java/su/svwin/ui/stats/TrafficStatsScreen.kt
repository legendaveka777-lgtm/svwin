package su.svwin.ui.stats

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import su.svwin.R
import su.svwin.ui.connect.Formatting
import su.svwin.ui.theme.SvRadius
import su.svwin.ui.theme.SvSpacing
import su.svwin.ui.theme.tabular

@Composable
fun TrafficStatsScreen(viewModel: TrafficStatsViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    // The 1 Hz collection lives in the ViewModel and is cancelled here, so a
    // screen left in the back stack does not keep reading native counters.
    DisposableEffect(viewModel) {
        viewModel.start()
        onDispose { viewModel.stop() }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            horizontal = SvSpacing.lg,
            vertical = SvSpacing.md,
        ),
        verticalArrangement = Arrangement.spacedBy(SvSpacing.sm),
    ) {
        item(key = "session") { SessionCard(state) }
        item(key = "counters") { CountersCard(state) }
        item(key = "sparkline") { SparklineCard(state) }
        if (state.error != null) {
            item(key = "error") {
                Text(
                    text = state.error.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun SessionCard(state: TrafficUiState) {
    StatsCard(title = stringResource(R.string.traffic_session_title)) {
        Text(
            text = Formatting.duration(state.uptimeMs),
            style = MaterialTheme.typography.displaySmall.tabular(),
        )
        Text(
            text = stringResource(R.string.traffic_uptime_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        StatsRow(
            label = stringResource(R.string.traffic_server_label),
            value = state.serverName ?: stringResource(R.string.traffic_server_none),
        )
    }
}

@Composable
private fun CountersCard(state: TrafficUiState) {
    StatsCard(title = stringResource(R.string.traffic_counters_title)) {
        StatsRow(
            label = stringResource(R.string.traffic_download_total),
            value = Formatting.bytes(state.rxBytes),
        )
        StatsRow(
            label = stringResource(R.string.traffic_upload_total),
            value = Formatting.bytes(state.txBytes),
        )
        StatsRow(
            label = stringResource(R.string.traffic_total),
            value = Formatting.bytes(state.totalBytes),
        )
        StatsRow(
            label = stringResource(R.string.traffic_download_rate),
            value = Formatting.speed(state.rxBytesPerSecond),
        )
        StatsRow(
            label = stringResource(R.string.traffic_upload_rate),
            value = Formatting.speed(state.txBytesPerSecond),
        )
    }
}

@Composable
private fun SparklineCard(state: TrafficUiState) {
    StatsCard(title = stringResource(R.string.traffic_sparkline_title)) {
        SpeedSparkline(
            samples = state.samples,
            modifier = Modifier
                .fillMaxWidth()
                .height(72.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(SvSpacing.md),
        ) {
            LegendDot(
                color = MaterialTheme.colorScheme.primary,
                label = stringResource(R.string.traffic_download),
            )
            LegendDot(
                color = MaterialTheme.colorScheme.tertiary,
                label = stringResource(R.string.traffic_upload),
            )
        }
    }
}

/**
 * Two normalized speed lines over the shared window peak. Canvas only: no
 * chart dependency is added for one small graph.
 */
@Composable
private fun SpeedSparkline(samples: SpeedHistorySnapshot, modifier: Modifier = Modifier) {
    val rxColor = MaterialTheme.colorScheme.primary
    val txColor = MaterialTheme.colorScheme.tertiary
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val description = stringResource(R.string.traffic_sparkline_cd)

    Canvas(modifier = modifier.semantics { contentDescription = description }) {
        val stroke = 2.dp.toPx()
        val inset = stroke
        val height = size.height - inset * 2
        val width = size.width

        drawLine(
            color = gridColor,
            start = Offset(0f, size.height - inset),
            end = Offset(width, size.height - inset),
            strokeWidth = 1.dp.toPx(),
        )

        fun drawSeries(values: List<Float>, color: Color) {
            if (values.isEmpty()) return
            if (values.size == 1) {
                drawCircle(
                    color = color,
                    radius = stroke,
                    center = Offset(width / 2f, size.height - inset - values[0] * height),
                )
                return
            }
            val path = Path()
            values.forEachIndexed { index, value ->
                val x = index.toFloat() / (values.size - 1) * width
                val y = size.height - inset - value.coerceIn(0f, 1f) * height
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path = path,
                color = color,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }

        drawSeries(samples.rx, rxColor)
        drawSeries(samples.tx, txColor)
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(modifier = Modifier.size(8.dp)) {
            drawCircle(color)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

@Composable
private fun StatsCard(title: String, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(SvRadius.card),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(SvSpacing.card),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun StatsRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.tabular(),
            textAlign = TextAlign.End,
            modifier = Modifier
                .padding(start = SvSpacing.md)
                .weight(1f),
        )
    }
}

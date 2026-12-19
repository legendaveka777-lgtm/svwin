package su.svwin.ui.about

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import su.svwin.BuildConfig
import su.svwin.R
import su.svwin.core.CoreVersion
import su.svwin.ui.components.SvInfoRow
import su.svwin.ui.theme.SvRadius
import su.svwin.ui.theme.SvSpacing

/** A-01: app/core versions and the device facts useful for support. */
@Composable
fun AboutScreen(onBack: () -> Unit) {
    val coreVersion = remember { CoreVersion.read() }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(SvSpacing.lg),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(bottom = SvSpacing.sm),
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.about_back),
                    )
                }
                Text(
                    text = stringResource(R.string.about_title),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Surface(
                shape = RoundedCornerShape(SvRadius.card),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(
                        horizontal = SvSpacing.lg,
                        vertical = SvSpacing.xs,
                    ),
                ) {
                    SvInfoRow(
                        title = stringResource(R.string.about_app_version),
                        value = BuildConfig.VERSION_NAME,
                    )
                    SvInfoRow(
                        title = stringResource(R.string.about_core_version),
                        value = coreVersion ?: stringResource(R.string.about_core_unavailable),
                    )
                    SvInfoRow(
                        title = stringResource(R.string.about_android),
                        value = Build.VERSION.RELEASE,
                    )
                    SvInfoRow(
                        title = stringResource(R.string.about_abi),
                        value = Build.SUPPORTED_ABIS.firstOrNull()
                            ?: stringResource(R.string.about_unknown),
                        divider = false,
                    )
                }
            }
        }
    }
}

package su.svwin.ui.servers

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import su.svwin.R
import su.svwin.data.QrCode
import su.svwin.data.SubscriptionUrl
import su.svwin.ui.qr.QrImages

/**
 * Import dialog: paste text, scan a QR photo or pick a QR image. It only
 * collects text; the caller opens the subscription dialog for confirmation.
 */
@Composable
fun ImportQrDialog(
    state: ImportDialogState,
    onTextChange: (String) -> Unit,
    onImage: (Uri) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var captureUri by remember { mutableStateOf<Uri?>(null) }
    // The camera app writes into our FileProvider Uri, so the intent must
    // carry the write grant itself (TakePicture does not add it).
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) captureUri?.let(onImage)
    }
    val cameraAvailable = remember(context) {
        Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            .resolveActivity(context.packageManager) != null
    }
    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri -> uri?.let(onImage) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.import_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = state.text,
                    onValueChange = onTextChange,
                    label = { Text(stringResource(R.string.import_field_label)) },
                    minLines = 3,
                    maxLines = 6,
                    isError = state.error != null,
                    supportingText = {
                        Text(
                            text = state.error ?: stringResource(R.string.import_field_hint),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                            as ClipboardManager
                        val text = clipboard.primaryClip
                            ?.takeIf { it.itemCount > 0 }
                            ?.getItemAt(0)
                            ?.coerceToText(context)
                            ?.toString()
                        if (!text.isNullOrEmpty()) onTextChange(text)
                    }) {
                        Text(stringResource(R.string.import_paste))
                    }
                    TextButton(
                        enabled = cameraAvailable,
                        onClick = {
                            val file = QrImages.newCaptureFile(context)
                            val uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                file,
                            )
                            captureUri = uri
                            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                                .putExtra(MediaStore.EXTRA_OUTPUT, uri)
                                .addFlags(
                                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                                )
                            cameraLauncher.launch(intent)
                        },
                    ) {
                        Text(stringResource(R.string.import_camera))
                    }
                    TextButton(onClick = { galleryLauncher.launch("image/*") }) {
                        Text(stringResource(R.string.import_gallery))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.import_continue))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.subscription_cancel))
            }
        },
    )
}

/**
 * Export dialog: a QR for the subscription URL and for the selected server's
 * share link. The text is masked on screen; the QR itself carries the secret.
 */
@Composable
fun ExportQrDialog(
    state: ExportDialogState,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val hasContent = state.subscriptionUrl != null || state.serverLink != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.export_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                state.subscriptionUrl?.let { url ->
                    ExportSection(
                        title = stringResource(R.string.export_subscription_section),
                        content = url,
                        display = SubscriptionUrl.mask(url),
                        fileName = "subscription",
                    )
                }
                state.serverName?.let { name ->
                    ExportSection(
                        title = stringResource(R.string.export_server_section, name),
                        content = state.serverLink,
                        display = state.serverLink?.let(SubscriptionUrl::mask)
                            ?: stringResource(R.string.export_unsupported),
                        fileName = "server",
                    )
                }
                if (!hasContent && state.serverName == null) {
                    Text(stringResource(R.string.export_nothing))
                }
                if (hasContent) {
                    Text(
                        text = stringResource(R.string.export_secret_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.export_close))
            }
        },
    )
}

@Composable
private fun ExportSection(
    title: String,
    content: String?,
    display: String,
    fileName: String,
) {
    val context = LocalContext.current
    Text(text = title, style = MaterialTheme.typography.titleSmall)
    if (content == null) {
        Text(
            text = display,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val bitmap = remember(content) {
        runCatching { QrImages.toBitmap(QrCode.encode(content, size = QR_SIZE)) }.getOrNull()
    }
    if (bitmap == null) {
        Text(
            text = stringResource(R.string.export_qr_failed),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        return
    }
    Image(
        bitmap = bitmap.asImageBitmap(),
        contentDescription = stringResource(R.string.export_qr_description),
        modifier = Modifier.size(220.dp),
    )
    Text(
        text = display,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("SvWin", content))
        }) {
            Text(stringResource(R.string.export_copy))
        }
        TextButton(onClick = {
            val intent = QrImages.shareIntent(context, bitmap, fileName)
            context.startActivity(Intent.createChooser(intent, null))
        }) {
            Text(stringResource(R.string.export_share))
        }
    }
}

private const val QR_SIZE = 640

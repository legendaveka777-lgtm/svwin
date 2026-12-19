package su.svwin.ui.servers

/** UI state of the QR/clipboard import dialog. */
data class ImportDialogState(
    val visible: Boolean = false,
    val text: String = "",
    val error: String? = null,
)

/**
 * Content of the export dialog.
 *
 * [subscriptionUrl] is only set for a fetched (https) subscription: exporting
 * a share-link source would duplicate the server QR. [serverLink] is `null`
 * when the selected protocol has no standard share link.
 */
data class ExportDialogState(
    val subscriptionUrl: String? = null,
    val serverName: String? = null,
    val serverLink: String? = null,
)

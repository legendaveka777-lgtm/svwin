package su.svwin.data

import su.svwin.config.Hwid

/** Outcome of resolving the HWID for the selected [HwidMode]. */
sealed interface HwidResolution {
    /** The value that will go on the wire (`x-hwid` / identity JSON). */
    data class Resolved(val hwid: String) : HwidResolution

    /** `auto` mode was selected but the platform did not provide an Android ID. */
    data object MissingAndroidId : HwidResolution

    /** The selected mode's value is empty or not safe to send as a header. */
    data object InvalidValue : HwidResolution
}

/**
 * HWID state machine shared by the settings preview and the connect path.
 *
 * Mirrors `svwin_identity::resolve` (`crates/svwin-identity/src/lib.rs`):
 * `custom` is trimmed, `auto` and `preset` are sent verbatim. Every mode is
 * still checked against [Hwid] before it can reach an HTTP header.
 */
object HwidIdentity {

    fun resolve(
        mode: HwidMode,
        customValue: String,
        presetValue: String,
        androidId: String?,
    ): HwidResolution = when (mode) {
        HwidMode.AUTO -> androidId
            ?.takeIf { it.isNotBlank() }
            ?.let { HwidResolution.Resolved(it) }
            ?: HwidResolution.MissingAndroidId

        HwidMode.CUSTOM -> Hwid.normalize(customValue)
            ?.let { HwidResolution.Resolved(it) }
            ?: HwidResolution.InvalidValue

        HwidMode.PRESET -> presetValue
            .takeIf { Hwid.validate(it) is Hwid.Validation.Valid }
            ?.let { HwidResolution.Resolved(it) }
            ?: HwidResolution.InvalidValue
    }
}

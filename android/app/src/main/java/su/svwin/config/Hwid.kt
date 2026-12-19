package su.svwin.config

/**
 * HWID validation for values that end up in HTTP headers
 * (/12).
 *
 * The rule is deliberately conservative: printable ASCII without spaces and
 * control characters. It does not enforce a vendor regex, because panels other
 * than Remnawave may accept a different alphabet.
 */
object Hwid {

    const val MAX_LENGTH = 128

    sealed interface Validation {
        data object Valid : Validation

        data class Invalid(val reason: Reason) : Validation
    }

    enum class Reason {
        EMPTY,
        TOO_LONG,
        NON_ASCII,
        FORBIDDEN_CHARACTER,
    }

    fun validate(raw: String): Validation {
        val value = raw.trim()
        return when {
            value.isEmpty() -> Validation.Invalid(Reason.EMPTY)
            value.length > MAX_LENGTH -> Validation.Invalid(Reason.TOO_LONG)
            // Space, CR, LF, NUL, DEL and the remaining control characters.
            value.any { it.code <= SPACE_CODE || it.code == DELETE_CODE } ->
                Validation.Invalid(Reason.FORBIDDEN_CHARACTER)

            value.any { it.code > ASCII_MAX } -> Validation.Invalid(Reason.NON_ASCII)
            else -> Validation.Valid
        }
    }

    /** Returns the trimmed HWID, or null when it is not safe to send. */
    fun normalize(raw: String): String? = when (validate(raw)) {
        Validation.Valid -> raw.trim()
        is Validation.Invalid -> null
    }

    private const val ASCII_MAX = 0x7E
    private const val SPACE_CODE = 0x20
    private const val DELETE_CODE = 0x7F
}

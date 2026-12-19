package su.svwin.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HwidTest {

    @Test
    fun acceptsDefaultValueAndCommonPanelAlphabet() {
        assertEquals(Hwid.Validation.Valid, Hwid.validate("1"))
        assertEquals(Hwid.Validation.Valid, Hwid.validate("abcDEF012=-"))
        assertEquals(Hwid.Validation.Valid, Hwid.validate("  padded  "))
    }

    @Test
    fun rejectsEmptyAndWhitespaceOnly() {
        assertEquals(Hwid.Validation.Invalid(Hwid.Reason.EMPTY), Hwid.validate(""))
        assertEquals(Hwid.Validation.Invalid(Hwid.Reason.EMPTY), Hwid.validate("   "))
    }

    @Test
    fun lengthBoundaryIs128() {
        assertEquals(Hwid.Validation.Valid, Hwid.validate("a".repeat(Hwid.MAX_LENGTH)))
        assertEquals(
            Hwid.Validation.Invalid(Hwid.Reason.TOO_LONG),
            Hwid.validate("a".repeat(Hwid.MAX_LENGTH + 1)),
        )
    }

    @Test
    fun rejectsNonAscii() {
        assertEquals(Hwid.Validation.Invalid(Hwid.Reason.NON_ASCII), Hwid.validate("устройство"))
    }

    @Test
    fun rejectsControlCharactersAndSpacesInsideValue() {
        assertEquals(
            Hwid.Validation.Invalid(Hwid.Reason.FORBIDDEN_CHARACTER),
            Hwid.validate("a\r\nb"),
        )
        assertEquals(
            Hwid.Validation.Invalid(Hwid.Reason.FORBIDDEN_CHARACTER),
            Hwid.validate("a b"),
        )
    }

    @Test
    fun rejectsDeleteCharacter() {
        assertEquals(
            Hwid.Validation.Invalid(Hwid.Reason.FORBIDDEN_CHARACTER),
            Hwid.validate("a\u007Fb"),
        )
    }

    @Test
    fun normalizeTrimsAndRejectsInvalid() {
        assertEquals("abc", Hwid.normalize("  abc "))
        assertNull(Hwid.normalize("a\nb"))
    }
}

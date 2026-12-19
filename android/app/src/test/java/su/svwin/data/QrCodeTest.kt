package su.svwin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrCodeTest {

    @Test
    fun shortTextRoundTrips() {
        val text = "https://panel.example/sub/TOKEN"

        assertEquals(text, QrCode.decode(QrCode.encode(text)))
    }

    @Test
    fun longShareLinkRoundTrips() {
        val text = "vless://11111111-1111-4111-8111-111111111111@a.example:443" +
            "?type=ws&security=reality&sni=cdn.example.com&pbk=abc&sid=0123" +
            "&path=%2Fws%3Fed%3D2048&host=cdn.example.com&fp=chrome" +
            "#%F0%9F%87%A9%F0%9F%87%AA%20Deutschland%20%7C%20Node"

        assertEquals(text, QrCode.decode(QrCode.encode(text)))
    }

    @Test
    fun unicodeRoundTrips() {
        val text = "сервер 🇩🇪 | Deutschland"

        assertEquals(text, QrCode.decode(QrCode.encode(text)))
    }

    @Test
    fun sizedMatrixStillDecodes() {
        val text = "trojan://secret@b.example:8443#B"

        val matrix = QrCode.encode(text, size = 512)

        assertEquals(512, matrix.width)
        assertEquals(text, QrCode.decode(matrix))
    }

    @Test
    fun emptyTextIsRejected() {
        try {
            QrCode.encode("")
            throw AssertionError("empty payload must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun oversizedTextIsRejected() {
        try {
            QrCode.encode("x".repeat(QrCode.MAX_TEXT_LENGTH + 1))
            throw AssertionError("oversized payload must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun blankMatrixDecodesToNull() {
        val matrix = com.google.zxing.common.BitMatrix(40, 40)

        assertNull(QrCode.decode(matrix))
    }

    @Test
    fun garbagePixelsDecodeToNull() {
        val pixels = IntArray(64 * 64) { 0xFF00FF00.toInt() }

        assertNull(QrCode.decodePixels(pixels, 64, 64))
    }

    @Test
    fun truncatedPixelBufferDecodesToNull() {
        assertNull(QrCode.decodePixels(IntArray(4), 64, 64))
    }
}

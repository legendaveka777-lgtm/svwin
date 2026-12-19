package su.svwin.data

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.BitMatrix
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter

/**
 * QR encoding/decoding on top of ZXing core.
 *
 * The matrix-level API is pure JVM so it is covered by local unit tests; the
 * Android `Bitmap` conversion lives in `ui/qr/QrImages.kt`.
 */
object QrCode {

    /** Above this the QR symbol gets dense enough to be hard to scan. */
    const val MAX_TEXT_LENGTH = 2_000

    /**
     * Encodes [text] into a square matrix with a one-module quiet zone.
     *
     * @param size pixel size of the symbol; `0` picks the smallest size that
     * fits the payload (each module stays at least one pixel).
     * @throws IllegalArgumentException when [text] is empty or too long.
     */
    fun encode(text: String, size: Int = 0): BitMatrix {
        require(text.isNotEmpty()) { "QR payload is empty" }
        require(text.length <= MAX_TEXT_LENGTH) { "QR payload is too long" }
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to 4,
            EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M,
        )
        return QRCodeWriter().encode(
            text,
            BarcodeFormat.QR_CODE,
            size.coerceAtLeast(0),
            size.coerceAtLeast(0),
            hints,
        )
    }

    /** Decodes a QR matrix; `null` when it is not a readable QR symbol. */
    fun decode(matrix: BitMatrix): String? {
        val width = matrix.width
        val height = matrix.height
        if (width <= 0 || height <= 0) return null
        // A minimal-size symbol is one pixel per module, which ZXing's
        // detector cannot lock onto: render small matrices at 2x.
        val scale = if (width <= MAX_UPSCALED_SIDE) 2 else 1
        val scaledWidth = width * scale
        val scaledHeight = height * scale
        val pixels = IntArray(scaledWidth * scaledHeight)
        for (y in 0 until scaledHeight) {
            for (x in 0 until scaledWidth) {
                pixels[y * scaledWidth + x] =
                    if (matrix.get(x / scale, y / scale)) BLACK else WHITE
            }
        }
        return decodePixels(pixels, scaledWidth, scaledHeight)
    }

    /**
     * Decodes a QR symbol from ARGB [pixels]; `null` for an unreadable image.
     * Used for photos/gallery images, where the source is not a clean matrix.
     */
    fun decodePixels(pixels: IntArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
        val reader = MultiFormatReader().apply { setHints(hints) }
        return try {
            val source = RGBLuminanceSource(width, height, pixels)
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        } catch (_: com.google.zxing.ReaderException) {
            null
        } finally {
            reader.reset()
        }
    }

    private const val BLACK = 0xFF000000.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()

    /** Matrices up to this side are rendered at 2x before decoding. */
    private const val MAX_UPSCALED_SIDE = 400
}

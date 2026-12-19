package su.svwin.ui.qr

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import com.google.zxing.common.BitMatrix
import java.io.File
import java.io.FileOutputStream
import su.svwin.data.QrCode

/**
 * Android glue for [QrCode]: bitmap rendering and decoding from a Uri.
 *
 * QR decoding needs the real pixels, so large camera photos are downsampled
 * to a bounded size instead of allocating the full sensor resolution.
 */
object QrImages {

    /** Longest side kept when decoding an image; QR modules stay readable. */
    private const val MAX_DECODE_SIDE = 2_048

    /** Renders [matrix] as a square bitmap, one module per pixel. */
    fun toBitmap(matrix: BitMatrix): Bitmap {
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = if (matrix.get(x, y)) BLACK else WHITE
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    /** Decodes the QR in the image at [uri]; `null` when it is not readable. */
    fun decode(context: Context, uri: Uri): String? {
        val bitmap = loadScaled(context, uri) ?: return null
        return try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            QrCode.decodePixels(pixels, bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun loadScaled(context: Context, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_DECODE_SIDE) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        }
    }

    /** Creates a fresh file in `cacheDir/qr` for a camera capture. */
    fun newCaptureFile(context: Context): File {
        val directory = File(context.cacheDir, "qr")
        if (!directory.exists() && !directory.mkdirs()) {
            throw java.io.IOException("cannot create $directory")
        }
        // An old capture is a QR with credentials: never keep it around.
        directory.listFiles()?.forEach { it.delete() }
        return File(directory, "capture-${System.currentTimeMillis()}.jpg")
    }

    /** Writes [bitmap] to `cacheDir/qr` and returns an `ACTION_SEND` intent. */
    fun shareIntent(context: Context, bitmap: Bitmap, name: String): Intent {
        val directory = File(context.cacheDir, "qr")
        if (!directory.exists() && !directory.mkdirs()) {
            throw java.io.IOException("cannot create $directory")
        }
        val file = File(directory, "$name-${System.currentTimeMillis()}.png")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("QR", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private const val BLACK = 0xFF000000.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()
}

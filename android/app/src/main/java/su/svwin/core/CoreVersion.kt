package su.svwin.core

import android.util.Log

/**
 * Single source for the Rust core version string.
 *
 * The native library may be missing (unsupported ABI) or fail to initialise;
 * callers get `null` and show an "unavailable" label instead of crashing.
 */
object CoreVersion {

    fun read(): String? = try {
        NativeCore.version()
    } catch (error: LinkageError) {
        Log.w(TAG, "native core unavailable", error)
        null
    } catch (error: RuntimeException) {
        Log.w(TAG, "native core version failed", error)
        null
    }

    private const val TAG = "CoreVersion"
}

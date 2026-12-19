package su.svwin.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class SubscriptionErrorsTest {

    @Test
    fun mapsCallerErrorsToInvalidInput() {
        assertEquals(
            SubscriptionError.InvalidInput("bad url"),
            SubscriptionErrors.fromThrowable(IllegalArgumentException("bad url")),
        )
    }

    @Test
    fun mapsEnvironmentErrorsToLoadFailed() {
        assertEquals(
            SubscriptionError.LoadFailed("HTTP 404"),
            SubscriptionErrors.fromThrowable(IllegalStateException("HTTP 404")),
        )
    }

    @Test
    fun mapsLinkageErrorsToNativeUnavailable() {
        assertEquals(
            SubscriptionError.NativeUnavailable,
            SubscriptionErrors.fromThrowable(UnsatisfiedLinkError("no symbol")),
        )
    }

    @Test
    fun mapsParseAndStorageErrors() {
        assertEquals(
            SubscriptionError.ParseFailed("broken"),
            SubscriptionErrors.fromThrowable(SubscriptionParseException("broken")),
        )
        assertEquals(
            SubscriptionError.StorageFailed("disk"),
            SubscriptionErrors.fromThrowable(IOException("disk")),
        )
    }

    @Test
    fun leavesUnknownErrorsUnmapped() {
        assertNull(SubscriptionErrors.fromThrowable(RuntimeException("boom")))
        assertNull(SubscriptionErrors.fromThrowable(OutOfMemoryError()))
    }
}

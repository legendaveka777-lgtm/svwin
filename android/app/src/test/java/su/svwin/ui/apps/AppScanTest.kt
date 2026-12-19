package su.svwin.ui.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Installed-app scan: a restricted or throwing package query must never leave
 * the picker with a silent empty list (the vivo report), so the next flags are
 * tried and the reasons are kept.
 */
class AppScanTest {

    private val browser = InstalledApp("com.example.browser", "Browser")
    private val chat = InstalledApp("com.example.chat", "Chat")

    @Test
    fun firstQueryThrowingFallsBackToWiderFlags() {
        val result = scanInstalledApps(
            listOf(
                AppScanAttempt(flags = 0) { throw SecurityException("package visibility") },
                AppScanAttempt(flags = 7) { listOf(browser, chat) },
            ),
        )

        assertEquals(listOf(browser, chat), result.apps)
        assertEquals(7, result.flags)
        assertTrue(result.hadError)
        assertEquals(1, result.failures.size)
        assertTrue(result.failures.single().contains("SecurityException"))
    }

    @Test
    fun emptyFirstQueryIsRetriedWithTheNextFlags() {
        val result = scanInstalledApps(
            listOf(
                AppScanAttempt(flags = 0) { emptyList() },
                AppScanAttempt(flags = 7) { listOf(chat) },
            ),
        )

        assertEquals(listOf(chat), result.apps)
        assertEquals(7, result.flags)
        assertFalse(result.hadError)
        assertEquals(listOf("flags=0: empty"), result.failures)
    }

    @Test
    fun everyQueryEmptyIsEmptyButNotAnError() {
        val result = scanInstalledApps(
            listOf(
                AppScanAttempt(flags = 0) { emptyList() },
                AppScanAttempt(flags = 7) { emptyList() },
            ),
        )

        assertTrue(result.apps.isEmpty())
        assertNull(result.flags)
        assertFalse(result.hadError)
        assertEquals(2, result.failures.size)
    }

    @Test
    fun everyQueryThrowingKeepsEveryReason() {
        val result = scanInstalledApps(
            listOf(
                AppScanAttempt(flags = 0) { throw RuntimeException("boom") },
                AppScanAttempt(flags = 7) { throw IllegalArgumentException("bad flags") },
            ),
        )

        assertTrue(result.apps.isEmpty())
        assertNull(result.flags)
        assertTrue(result.hadError)
        assertEquals(2, result.failures.size)
        assertTrue(result.failures[0].contains("RuntimeException"))
        assertTrue(result.failures[1].contains("IllegalArgumentException"))
    }
}

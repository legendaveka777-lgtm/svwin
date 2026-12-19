package su.svwin.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.ThemeMode

class ThemeResolutionTest {

    @Test
    fun systemFollowsTheSystemSetting() {
        assertFalse(isDarkTheme(ThemeMode.SYSTEM, systemInDarkTheme = false))
        assertTrue(isDarkTheme(ThemeMode.SYSTEM, systemInDarkTheme = true))
    }

    @Test
    fun explicitModesIgnoreTheSystemSetting() {
        assertFalse(isDarkTheme(ThemeMode.LIGHT, systemInDarkTheme = true))
        assertTrue(isDarkTheme(ThemeMode.DARK, systemInDarkTheme = false))
        assertTrue(isDarkTheme(ThemeMode.AMOLED, systemInDarkTheme = false))
    }

    @Test
    fun onlyAmoledUsesTheBlackPalette() {
        ThemeMode.entries.forEach { mode ->
            assertEquals(mode == ThemeMode.AMOLED, isAmoledTheme(mode))
        }
    }

    @Test
    fun amoledKeepsBlackSurfacesAndReadableText() {
        assertEquals(Color(0xFF000000), AmoledColorScheme.background)
        assertEquals(Color(0xFF000000), AmoledColorScheme.surface)
        // Containers stay above black so cards still read as elevated.
        assertTrue(AmoledColorScheme.surfaceContainerHigh != Color(0xFF000000))
    }

    @Test
    fun everyModeIsPersistedByItsUniqueName() {
        val names = ThemeMode.entries.map { it.name }
        assertEquals(names.size, names.toSet().size)
        ThemeMode.entries.forEach { mode ->
            assertEquals(mode, ThemeMode.fromStorage(mode.name))
        }
    }

    @Test
    fun unknownOrMissingStoredModeFallsBackToSystem() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage(""))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromStorage("SEPIA"))
    }
}

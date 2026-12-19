package su.svwin.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.ui.servers.PingChipColors
import su.svwin.ui.servers.PingFailure
import su.svwin.ui.servers.PingState
import su.svwin.ui.servers.pingChipColors

/**
 * WCAG 2.1 AA guard for the palettes: body text needs 4.5:1, large text and
 * non-text UI 3:1. The schemes are plain data, so this runs on the JVM.
 */
class ContrastTest {

    @Test
    fun contrastOfBlackAndWhiteIsTheMaximum() {
        assertEquals(21.0, contrastRatio(Color(0xFF000000), Color(0xFFFFFFFF)), 0.01)
    }

    @Test
    fun identicalColorsHaveNoContrast() {
        assertEquals(1.0, contrastRatio(Color(0xFF4F46E5), Color(0xFF4F46E5)), 0.01)
    }

    @Test
    fun contrastIsSymmetric() {
        val a = Color(0xFF4F46E5)
        val b = Color(0xFFFBF8FF)
        assertEquals(contrastRatio(a, b), contrastRatio(b, a), 0.0001)
    }

    @Test
    fun lightSchemeTextMeetsAa() {
        assertSchemeText(LightColorScheme)
        assertStatusText(LightStatusColors, LightColorScheme.surface)
    }

    @Test
    fun darkSchemeTextMeetsAa() {
        assertSchemeText(DarkColorScheme)
        assertStatusText(DarkStatusColors, DarkColorScheme.surface)
    }

    @Test
    fun amoledSchemeTextMeetsAa() {
        assertSchemeText(AmoledColorScheme)
        // AMOLED shares the dark status colors, checked against true black.
        assertContrast("success on amoled surface", DarkStatusColors.success, AmoledColorScheme.surface)
        assertContrast("warning on amoled surface", DarkStatusColors.warning, AmoledColorScheme.surface)
        assertContrast("neutral on amoled surface", DarkStatusColors.neutral, AmoledColorScheme.surface)
    }

    /**
     * Every latency chip state in every theme (D4/D5): the old 14 % tint of the
     * accent fell to ~4.2:1 on a card in the light theme.
     */
    @Test
    fun pingChipTextMeetsAaInEveryStateAndTheme() {
        val themes = listOf(
            Triple("light", LightColorScheme, LightStatusColors),
            Triple("dark", DarkColorScheme, DarkStatusColors),
            Triple("amoled", AmoledColorScheme, DarkStatusColors),
        )
        val states = listOf(
            PingState.Idle,
            PingState.Checking,
            PingState.Unavailable,
            PingState.Failed(PingFailure.TIMEOUT),
            PingState.Ok(20),
            PingState.Ok(120),
            PingState.Ok(250),
            PingState.Ok(700),
            PingState.Ok(40, tcpMs = 10),
            PingState.Ok(700, realFailure = PingFailure.TIMEOUT),
        )
        themes.forEach { (name, scheme, status) ->
            states.forEach { state ->
                val chip: PingChipColors = pingChipColors(state, scheme, status)
                val ratio = contrastRatio(chip.content, chip.container)
                assertTrue("$name $state: $ratio < $WCAG_AA_TEXT", ratio >= WCAG_AA_TEXT)
            }
        }
    }

    /** The disabled «Проверка…» button keeps its tonal pair (D4). */
    @Test
    fun pingButtonTextMeetsAaWhileDisabled() {
        listOf(LightColorScheme, DarkColorScheme, AmoledColorScheme).forEach { scheme ->
            assertContrast(
                "disabled ping button",
                scheme.onSecondaryContainer,
                scheme.secondaryContainer,
            )
        }
    }

    /**
     * Pairs actually painted by the Settings and Connect screens: tonal cards,
     * the disabled connect button and the status containers.
     */
    @Test
    fun screenSurfacePairsMeetAa() {
        listOf(
            Triple("light", LightColorScheme, LightStatusColors),
            Triple("dark", DarkColorScheme, DarkStatusColors),
            Triple("amoled", AmoledColorScheme, DarkStatusColors),
        ).forEach { (name, scheme, status) ->
            assertContrast(
                "$name onSurfaceVariant/surfaceContainerLow",
                scheme.onSurfaceVariant,
                scheme.surfaceContainerLow,
            )
            assertContrast(
                "$name primary/surfaceContainerLow",
                scheme.primary,
                scheme.surfaceContainerLow,
            )
            assertContrast(
                "$name onSurfaceVariant/surfaceContainer",
                scheme.onSurfaceVariant,
                scheme.surfaceContainer,
            )
            assertContrast(
                "$name onSurface/surfaceContainerHigh",
                scheme.onSurface,
                scheme.surfaceContainerHigh,
            )
            assertContrast(
                "$name onSecondaryContainer/secondaryContainer",
                scheme.onSecondaryContainer,
                scheme.secondaryContainer,
            )
            // Disabled connect button.
            assertContrast(
                "$name onSurfaceVariant/surfaceContainerHighest",
                scheme.onSurfaceVariant,
                scheme.surfaceContainerHighest,
            )
            assertContrast(
                "$name success/successContainer",
                status.success,
                status.successContainer,
            )
            assertContrast(
                "$name warning/warningContainer",
                status.warning,
                status.warningContainer,
            )
        }
    }

    /** Outlines are non-text UI: WCAG asks for 3:1, not 4.5:1. */
    @Test
    fun outlinesMeetNonTextContrast() {
        listOf(LightColorScheme, DarkColorScheme, AmoledColorScheme).forEach { scheme ->
            val ratio = contrastRatio(scheme.outline, scheme.surface)
            assertTrue("outline/surface: $ratio < $WCAG_AA_LARGE", ratio >= WCAG_AA_LARGE)
        }
    }

    private fun assertSchemeText(scheme: ColorScheme) {
        val pairs = mapOf(
            "onSurface/surface" to (scheme.onSurface to scheme.surface),
            "onBackground/background" to (scheme.onBackground to scheme.background),
            "onSurfaceVariant/surface" to (scheme.onSurfaceVariant to scheme.surface),
            "onSurfaceVariant/surfaceVariant" to (scheme.onSurfaceVariant to scheme.surfaceVariant),
            "onSurface/surfaceContainerHigh" to (scheme.onSurface to scheme.surfaceContainerHigh),
            "primary/surface" to (scheme.primary to scheme.surface),
            "error/surface" to (scheme.error to scheme.surface),
            "onPrimary/primary" to (scheme.onPrimary to scheme.primary),
            "onPrimaryContainer/primaryContainer" to
                (scheme.onPrimaryContainer to scheme.primaryContainer),
            "onSecondary/secondary" to (scheme.onSecondary to scheme.secondary),
            "onSecondaryContainer/secondaryContainer" to
                (scheme.onSecondaryContainer to scheme.secondaryContainer),
            "onError/error" to (scheme.onError to scheme.error),
            "onErrorContainer/errorContainer" to
                (scheme.onErrorContainer to scheme.errorContainer),
        )
        pairs.forEach { (label, pair) -> assertContrast(label, pair.first, pair.second) }
    }

    private fun assertStatusText(colors: SvStatusColors, surface: Color) {
        assertContrast("success/surface", colors.success, surface)
        assertContrast("warning/surface", colors.warning, surface)
        assertContrast("neutral/surface", colors.neutral, surface)
        assertContrast(
            "onSuccessContainer/successContainer",
            colors.onSuccessContainer,
            colors.successContainer,
        )
        assertContrast(
            "onWarningContainer/warningContainer",
            colors.onWarningContainer,
            colors.warningContainer,
        )
    }

    private fun assertContrast(label: String, foreground: Color, background: Color) {
        val ratio = contrastRatio(foreground, background)
        assertTrue("$label: $ratio < $WCAG_AA_TEXT", ratio >= WCAG_AA_TEXT)
    }
}

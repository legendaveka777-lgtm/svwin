package su.svwin.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** The three HWID modes of the shared state machine (`svwin-identity::resolve`). */
class HwidIdentityTest {

    @Test
    fun autoModeUsesAndroidIdVerbatim() {
        assertEquals(
            HwidResolution.Resolved("9774d56d682e549c"),
            HwidIdentity.resolve(
                mode = HwidMode.AUTO,
                customValue = "1",
                presetValue = "preset",
                androidId = "9774d56d682e549c",
            ),
        )
    }

    @Test
    fun autoModeWithoutAndroidIdIsUnavailable() {
        assertEquals(
            HwidResolution.MissingAndroidId,
            HwidIdentity.resolve(HwidMode.AUTO, "1", "preset", null),
        )
        assertEquals(
            HwidResolution.MissingAndroidId,
            HwidIdentity.resolve(HwidMode.AUTO, "1", "preset", "   "),
        )
    }

    @Test
    fun customModeIsTrimmed() {
        assertEquals(
            HwidResolution.Resolved("my-hwid"),
            HwidIdentity.resolve(HwidMode.CUSTOM, "  my-hwid ", "preset", "android"),
        )
    }

    @Test
    fun customModeRejectsEmptyOrUnsafeValues() {
        assertEquals(
            HwidResolution.InvalidValue,
            HwidIdentity.resolve(HwidMode.CUSTOM, "   ", "preset", null),
        )
        assertEquals(
            HwidResolution.InvalidValue,
            HwidIdentity.resolve(HwidMode.CUSTOM, "bad value", "preset", null),
        )
    }

    @Test
    fun presetModeUsesPresetValueVerbatim() {
        assertEquals(
            HwidResolution.Resolved("preset-hwid"),
            HwidIdentity.resolve(HwidMode.PRESET, "custom", "preset-hwid", null),
        )
        // Unlike custom, preset is not trimmed (matches the Rust resolver).
        assertEquals(
            HwidResolution.Resolved(" preset "),
            HwidIdentity.resolve(HwidMode.PRESET, "custom", " preset ", null),
        )
    }

    @Test
    fun presetModeRejectsEmptyOrUnsafeValues() {
        assertEquals(
            HwidResolution.InvalidValue,
            HwidIdentity.resolve(HwidMode.PRESET, "custom", "", null),
        )
        assertEquals(
            HwidResolution.InvalidValue,
            HwidIdentity.resolve(HwidMode.PRESET, "custom", "bad value", null),
        )
    }
}

package su.svwin.ui.servers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.LoadedSubscription
import su.svwin.data.SubscriptionOutbound

class SubscriptionDialogControllerTest {

    private val subscription = LoadedSubscription(
        outbounds = listOf(SubscriptionOutbound("A", "vless")),
    )
    private val raw = """{"api_version":1,"outbounds":[]}"""

    private fun TestScope.controller(
        loader: suspend (String) -> SubscriptionLoadOutcome,
        saver: suspend (String, LoadedSubscription, String) -> String? = { _, _, _ -> null },
    ) = SubscriptionDialogController(scope = this, loader = loader, saver = saver)

    @Test
    fun opensWithSavedUrl() = runTest {
        val controller = controller({ SubscriptionLoadOutcome.Failed("unused") })

        controller.open("https://panel.example/sub")

        assertTrue(controller.state.value.visible)
        assertEquals("https://panel.example/sub", controller.state.value.url)
    }

    @Test
    fun addDialogStartsEmpty() = runTest {
        val controller = controller({ SubscriptionLoadOutcome.Failed("unused") })

        // «+» is an add action, not an edit of the saved subscription (D7).
        controller.open(null)

        assertTrue(controller.state.value.visible)
        assertEquals("", controller.state.value.url)
        assertNull(controller.state.value.preview)
    }

    @Test
    fun prefillOnlyFillsAnEmptyField() = runTest {
        val controller = controller({ SubscriptionLoadOutcome.Failed("unused") })
        controller.open(null)
        controller.onUrlChange("https://typed")
        controller.prefillUrl("https://saved")

        assertEquals("https://typed", controller.state.value.url)
    }

    @Test
    fun editingUrlResetsPreviewBackToLoad() = runTest {
        val controller = controller({ SubscriptionLoadOutcome.Loaded(subscription, raw) })
        controller.open(null)
        controller.onUrlChange("https://panel.example/sub")
        controller.load()
        advanceUntilIdle()
        assertNotNull(controller.state.value.preview)

        controller.onUrlChange("https://panel.example/other")

        assertNull(controller.state.value.preview)
        assertEquals("https://panel.example/other", controller.state.value.url)
    }

    @Test
    fun dismissCancelsInFlightLoad() = runTest {
        val gate = CompletableDeferred<SubscriptionLoadOutcome>()
        // Like the blocking JNI call: not cancellable while it runs.
        val controller = controller({ withContext(NonCancellable) { gate.await() } })
        controller.open("https://saved")
        controller.onUrlChange("https://new")
        controller.load()
        runCurrent()
        assertTrue(controller.state.value.loading)

        controller.dismiss()
        gate.complete(SubscriptionLoadOutcome.Loaded(subscription, raw))
        advanceUntilIdle()

        assertFalse(controller.state.value.visible)
        assertNull(controller.state.value.preview)
        assertFalse(controller.state.value.loading)
    }

    @Test
    fun failedLoadKeepsUrlForCorrection() = runTest {
        val controller = controller({ SubscriptionLoadOutcome.Failed("HTTP 404") })
        controller.open(null)
        controller.onUrlChange("https://panel.example/sub")
        controller.load()
        advanceUntilIdle()

        assertEquals("https://panel.example/sub", controller.state.value.url)
        assertEquals("HTTP 404", controller.state.value.error)
        assertNull(controller.state.value.preview)
        assertFalse(controller.state.value.loading)
    }

    @Test
    fun savePersistsPreviewAndCloses() = runTest {
        var savedUrl: String? = null
        var savedRaw: String? = null
        val controller = controller(
            loader = { SubscriptionLoadOutcome.Loaded(subscription, raw) },
            saver = { url, _, rawJson ->
                savedUrl = url
                savedRaw = rawJson
                null
            },
        )
        controller.open(null)
        controller.onUrlChange("  https://panel.example/sub  ")
        controller.load()
        advanceUntilIdle()

        controller.save()
        advanceUntilIdle()

        assertEquals("https://panel.example/sub", savedUrl)
        assertEquals(raw, savedRaw)
        assertFalse(controller.state.value.visible)
    }

    @Test
    fun saveFailureKeepsPreviewAndShowsError() = runTest {
        val controller = controller(
            loader = { SubscriptionLoadOutcome.Loaded(subscription, raw) },
            saver = { _, _, _ -> "Не удалось сохранить" },
        )
        controller.open(null)
        controller.onUrlChange("https://panel.example/sub")
        controller.load()
        advanceUntilIdle()

        controller.save()
        advanceUntilIdle()

        assertTrue(controller.state.value.visible)
        assertNotNull(controller.state.value.preview)
        assertEquals("Не удалось сохранить", controller.state.value.error)
    }

    @Test
    fun longUrlIsPassedIntactToLoaderAndSaver() = runTest {
        val longUrl = "https://panel.example.com/sub/" + "T".repeat(240) + "?format=json"
        var loadedUrl: String? = null
        var savedUrl: String? = null
        val controller = controller(
            loader = { url ->
                loadedUrl = url
                SubscriptionLoadOutcome.Loaded(subscription, raw)
            },
            saver = { url, _, _ ->
                savedUrl = url
                null
            },
        )
        controller.open(null)
        controller.onUrlChange(longUrl)
        controller.load()
        advanceUntilIdle()

        controller.save()
        advanceUntilIdle()

        assertEquals(longUrl, loadedUrl)
        assertEquals(longUrl, savedUrl)
        assertFalse(controller.state.value.visible)
    }
}

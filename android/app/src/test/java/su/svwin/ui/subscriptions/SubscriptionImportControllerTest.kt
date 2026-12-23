package su.svwin.ui.subscriptions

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
import su.svwin.data.SubscriptionMeta
import su.svwin.data.SubscriptionOutbound
import su.svwin.ui.servers.SubscriptionLoadOutcome

class SubscriptionImportControllerTest {

    private val subscription = LoadedSubscription(
        meta = SubscriptionMeta(title = "Panel"),
        outbounds = listOf(
            SubscriptionOutbound("A", "vless"),
            SubscriptionOutbound("B", "vless"),
            SubscriptionOutbound("direct", "direct"),
        ),
    )
    private val raw = """{"api_version":1,"outbounds":[]}"""

    private fun TestScope.controller(
        loader: suspend (String) -> SubscriptionLoadOutcome,
        saver: suspend (String, LoadedSubscription, String) -> String? = { _, _, _ -> null },
    ) = SubscriptionImportController(scope = this, loader = loader, saver = saver)

    private fun loaded() = SubscriptionLoadOutcome.Loaded(subscription, raw)

    @Test
    fun openResetsToFirstStepAndPrefills() = runTest {
        val controller = controller({ SubscriptionLoadOutcome.Failed("unused") })

        controller.open(" vless://one ")

        val state = controller.state.value
        assertTrue(state.visible)
        assertEquals(SubscriptionImportStep.URL, state.step)
        assertEquals("vless://one", state.url)
        assertNull(state.preview)
    }

    @Test
    fun successfulLoadMovesToReview() = runTest {
        val controller = controller({ loaded() })
        controller.open("https://panel.example/sub")

        controller.load()
        advanceUntilIdle()

        val state = controller.state.value
        assertEquals(SubscriptionImportStep.REVIEW, state.step)
        assertEquals("Panel", state.preview?.subscription?.meta?.title)
        assertFalse(state.loading)
        assertNull(state.error)
    }

    @Test
    fun failedLoadStaysOnUrlStepWithMessage() = runTest {
        val controller = controller({ SubscriptionLoadOutcome.Failed("HTTP 404") })
        controller.open("https://panel.example/sub")

        controller.load()
        advanceUntilIdle()

        val state = controller.state.value
        assertEquals(SubscriptionImportStep.URL, state.step)
        assertEquals("HTTP 404", state.error)
        assertNull(state.preview)
        assertFalse(state.loading)
    }

    @Test
    fun retryFailureKeepsReviewStep() = runTest {
        var fail = false
        val controller = controller({
            if (fail) SubscriptionLoadOutcome.Failed("timeout") else loaded()
        })
        controller.open("https://panel.example/sub")
        controller.load()
        advanceUntilIdle()

        fail = true
        controller.retry()
        advanceUntilIdle()

        val state = controller.state.value
        assertEquals(SubscriptionImportStep.REVIEW, state.step)
        assertEquals("timeout", state.error)
        assertNotNull(state.preview)
    }

    @Test
    fun editUrlReturnsToFirstStepAndClearsPreview() = runTest {
        val controller = controller({ loaded() })
        controller.open("https://panel.example/sub")
        controller.load()
        advanceUntilIdle()

        controller.editUrl()

        val state = controller.state.value
        assertEquals(SubscriptionImportStep.URL, state.step)
        assertEquals("https://panel.example/sub", state.url)
        assertNull(state.preview)
        assertNull(state.error)
    }

    @Test
    fun savePersistsPreviewAndMovesToDone() = runTest {
        var savedUrl: String? = null
        var savedRaw: String? = null
        val controller = controller(
            loader = { loaded() },
            saver = { url, _, rawJson ->
                savedUrl = url
                savedRaw = rawJson
                null
            },
        )
        controller.open("  https://panel.example/sub  ")
        controller.load()
        advanceUntilIdle()

        controller.save()
        advanceUntilIdle()

        assertEquals("https://panel.example/sub", savedUrl)
        assertEquals(raw, savedRaw)
        val state = controller.state.value
        assertEquals(SubscriptionImportStep.DONE, state.step)
        assertEquals("Panel", state.savedTitle)
        // direct has a tag and is counted; only tag-less outbounds are dropped.
        assertEquals(3, state.savedServerCount)
    }

    @Test
    fun saveFailureKeepsReviewAndShowsError() = runTest {
        val controller = controller(
            loader = { loaded() },
            saver = { _, _, _ -> "Не удалось сохранить" },
        )
        controller.open("https://panel.example/sub")
        controller.load()
        advanceUntilIdle()

        controller.save()
        advanceUntilIdle()

        val state = controller.state.value
        assertEquals(SubscriptionImportStep.REVIEW, state.step)
        assertEquals("Не удалось сохранить", state.error)
        assertNotNull(state.preview)
    }

    @Test
    fun dismissCancelsInFlightLoad() = runTest {
        val gate = CompletableDeferred<SubscriptionLoadOutcome>()
        // Like the blocking JNI call: not cancellable while it runs.
        val controller = controller({ withContext(NonCancellable) { gate.await() } })
        controller.open("https://panel.example/sub")
        controller.load()
        runCurrent()
        assertTrue(controller.state.value.loading)

        controller.dismiss()
        gate.complete(loaded())
        advanceUntilIdle()

        assertFalse(controller.state.value.visible)
        assertNull(controller.state.value.preview)
        assertFalse(controller.state.value.loading)
    }

    @Test
    fun backWalksTheSteps() = runTest {
        val controller = controller({ loaded() })
        controller.open("https://panel.example/sub")
        controller.load()
        advanceUntilIdle()
        assertEquals(SubscriptionImportStep.REVIEW, controller.state.value.step)

        controller.back()
        assertEquals(SubscriptionImportStep.URL, controller.state.value.step)

        controller.back()
        assertFalse(controller.state.value.visible)
    }
}

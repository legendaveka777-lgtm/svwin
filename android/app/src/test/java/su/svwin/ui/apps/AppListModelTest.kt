package su.svwin.ui.apps

import org.junit.Assert.assertEquals
import org.junit.Test

/** Search, sorting and selection helpers of the per-app picker. */
class AppListModelTest {

    private val browser = InstalledApp("com.example.browser", "Browser")
    private val chat = InstalledApp("com.example.chat", "Chat")
    private val bank = InstalledApp("com.example.bank", "Bank")
    private val apps = listOf(browser, chat, bank)

    @Test
    fun blankQueryKeepsEveryApp() {
        assertEquals(apps, filterApps(apps, "   "))
    }

    @Test
    fun searchMatchesLabelAndPackageCaseInsensitively() {
        assertEquals(listOf(browser), filterApps(apps, "BROW"))
        assertEquals(listOf(chat), filterApps(apps, "example.chat"))
        assertEquals(listOf(bank), filterApps(apps, "bank"))
    }

    @Test
    fun searchWithoutMatchesIsEmpty() {
        assertEquals(emptyList<InstalledApp>(), filterApps(apps, "telegram"))
    }

    @Test
    fun sortingIsByLabelThenPackage() {
        val sorted = sortApps(
            listOf(
                InstalledApp("com.z.chat", "Chat"),
                InstalledApp("com.a.bank", "Bank"),
                InstalledApp("com.a.chat", "Chat"),
            ),
        )

        assertEquals(
            listOf("Bank", "Chat", "Chat"),
            sorted.map { it.label },
        )
        assertEquals(
            listOf("com.a.chat", "com.z.chat"),
            sorted.filter { it.label == "Chat" }.map { it.packageName },
        )
    }

    @Test
    fun toggleAddsAndRemoves() {
        val selected = toggleSelected(emptySet(), "com.example.chat")
        assertEquals(setOf("com.example.chat"), selected)
        assertEquals(emptySet<String>(), toggleSelected(selected, "com.example.chat"))
    }

    @Test
    fun selectedAppsComeFirstThenAlphabetically() {
        val sorted = sortAppsSelectedFirst(apps, setOf(chat.packageName, bank.packageName))

        assertEquals(
            listOf("Bank", "Chat", "Browser"),
            sorted.map { it.label },
        )
    }

    @Test
    fun selectedFirstSortWithoutSelectionIsAlphabetical() {
        assertEquals(sortApps(apps), sortAppsSelectedFirst(apps, emptySet()))
    }

    @Test
    fun selectAllInFilterOnlyAddsVisibleApps() {
        val visible = filterApps(apps, "chat")
        val selected = selectAllInFilter(setOf(bank.packageName), visible)

        assertEquals(setOf(bank.packageName, chat.packageName), selected)
    }

    @Test
    fun clearInFilterOnlyRemovesVisibleApps() {
        val visible = filterApps(apps, "chat")
        val selected = setOf(bank.packageName, chat.packageName)
        val cleared = clearInFilter(selected, visible)

        assertEquals(setOf(bank.packageName), cleared)
    }

    @Test
    fun bulkActionsOnEmptyFilterChangeNothing() {
        val selected = setOf(bank.packageName)
        val visible = filterApps(apps, "telegram")

        assertEquals(selected, selectAllInFilter(selected, visible))
        assertEquals(selected, clearInFilter(selected, visible))
    }

    @Test
    fun missingSelectedListsOnlyUninstalledPackages() {
        assertEquals(
            listOf("com.gone.app"),
            missingSelected(setOf("com.gone.app", "com.example.chat"), apps),
        )
        assertEquals(emptyList<String>(), missingSelected(setOf("com.example.chat"), apps))
    }
}

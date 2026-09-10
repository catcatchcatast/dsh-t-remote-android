package com.dsh.t.remote.ui.filetransfer

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class FileTransferNavigationTest {
    @Test
    fun `download destination is the current directory rather than authorization root`() {
        assertThat(currentFileBrowserDestination(listOf("tree-root", "tree-root/current")))
            .isEqualTo("tree-root/current")
    }

    @Test
    fun `expanding phone keeps phone open and reduces remote to its path`() {
        assertThat(fileBrowserPaneMode(BrowserSide.PHONE, BrowserSide.PHONE))
            .isEqualTo(FileBrowserPaneMode.EXPANDED)
        assertThat(fileBrowserPaneMode(BrowserSide.REMOTE, BrowserSide.PHONE))
            .isEqualTo(FileBrowserPaneMode.PATH_ONLY)
    }

    @Test
    fun `expanding remote reduces phone to its path and keeps remote open`() {
        assertThat(fileBrowserPaneMode(BrowserSide.PHONE, BrowserSide.REMOTE))
            .isEqualTo(FileBrowserPaneMode.PATH_ONLY)
        assertThat(fileBrowserPaneMode(BrowserSide.REMOTE, BrowserSide.REMOTE))
            .isEqualTo(FileBrowserPaneMode.EXPANDED)
    }

    @Test
    fun `exactly one browser is expanded for each accordion state`() {
        BrowserSide.entries.forEach { expandedSide ->
            val expandedCount = BrowserSide.entries.count { pane ->
                fileBrowserPaneMode(pane, expandedSide) == FileBrowserPaneMode.EXPANDED
            }
            assertThat(expandedCount).isEqualTo(1)
        }
    }

    @Test
    fun `browsing destination keeps source selection`() {
        assertThat(
            shouldClearFileBrowserSelectionForNavigation(
                selectedSide = BrowserSide.PHONE,
                navigatedSide = BrowserSide.REMOTE,
            ),
        ).isFalse()
        assertThat(
            shouldClearFileBrowserSelectionForNavigation(
                selectedSide = BrowserSide.REMOTE,
                navigatedSide = BrowserSide.PHONE,
            ),
        ).isFalse()
    }

    @Test
    fun `browsing source clears selection that no longer belongs to visible directory`() {
        BrowserSide.entries.forEach { sourceSide ->
            assertThat(
                shouldClearFileBrowserSelectionForNavigation(
                    selectedSide = sourceSide,
                    navigatedSide = sourceSide,
                ),
            ).isTrue()
        }
    }
}

package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.workspace.TerminalOverlay
import com.toxicbakery.app.bison.common.screen.workspace.topTerminalOverlay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Tests the order in which system Back closes the overlays of the terminal screen. */
class TerminalOverlayTest {

    @Test
    fun noOpenOverlayGivesNullSoBackLeavesTheScreen() {
        assertNull(topTerminalOverlay(hasSelection = false, isComposerExpanded = false, isAgentDrawerOpen = false))
    }

    @Test
    fun oneOpenOverlayIsTheTopOverlay() {
        assertEquals(
            TerminalOverlay.Selection,
            topTerminalOverlay(hasSelection = true, isComposerExpanded = false, isAgentDrawerOpen = false),
        )
        assertEquals(
            TerminalOverlay.Composer,
            topTerminalOverlay(hasSelection = false, isComposerExpanded = true, isAgentDrawerOpen = false),
        )
        assertEquals(
            TerminalOverlay.AgentDrawer,
            topTerminalOverlay(hasSelection = false, isComposerExpanded = false, isAgentDrawerOpen = true),
        )
    }

    @Test
    fun aSelectionClosesBeforeTheComposerAndTheDrawer() {
        assertEquals(
            TerminalOverlay.Selection,
            topTerminalOverlay(hasSelection = true, isComposerExpanded = true, isAgentDrawerOpen = false),
        )
        assertEquals(
            TerminalOverlay.Selection,
            topTerminalOverlay(hasSelection = true, isComposerExpanded = false, isAgentDrawerOpen = true),
        )
        assertEquals(
            TerminalOverlay.Selection,
            topTerminalOverlay(hasSelection = true, isComposerExpanded = true, isAgentDrawerOpen = true),
        )
    }

    @Test
    fun theComposerClosesBeforeTheDrawer() {
        assertEquals(
            TerminalOverlay.Composer,
            topTerminalOverlay(hasSelection = false, isComposerExpanded = true, isAgentDrawerOpen = true),
        )
    }

    @Test
    fun theOrderOfTheValuesIsTheOrderOfTheClose() {
        assertEquals(
            listOf(TerminalOverlay.Selection, TerminalOverlay.Composer, TerminalOverlay.AgentDrawer),
            TerminalOverlay.entries,
        )
    }
}

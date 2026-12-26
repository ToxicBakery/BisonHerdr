package com.toxicbakery.app.bison.common.screen

import androidx.compose.ui.unit.dp
import com.toxicbakery.app.bison.common.screen.workspace.TerminalBarLayout
import com.toxicbakery.app.bison.common.screen.workspace.TerminalComposerLayout
import com.toxicbakery.app.bison.common.screen.workspace.TerminalHudLayout
import com.toxicbakery.app.bison.common.screen.workspace.TerminalLayoutSpec
import com.toxicbakery.app.bison.common.screen.workspace.terminalLayoutSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Tests the layout of the terminal screen on each side of each breakpoint, and for the sizes of the test devices. */
class TerminalLayoutSpecTest {

    @Test
    fun aWidthBelow600DpIsCompact() {
        val spec = terminalLayoutSpec(width = 599.dp, height = 800.dp)
        assertEquals(TerminalHudLayout.Compact, spec.hud)
        assertTrue(spec.isCompactWidth)
        assertTrue(spec.showsFocusedPaneOnly)
    }

    @Test
    fun aWidthOf600DpIsWide() {
        val spec = terminalLayoutSpec(width = 600.dp, height = 800.dp)
        assertEquals(TerminalHudLayout.Wide, spec.hud)
        assertFalse(spec.isCompactWidth)
        assertFalse(spec.showsFocusedPaneOnly)
    }

    @Test
    fun aWidthBelow760DpHasTheTwoRowBar() {
        assertEquals(TerminalBarLayout.TwoRows, terminalLayoutSpec(width = 411.dp, height = 800.dp).bar)
        assertEquals(TerminalBarLayout.TwoRows, terminalLayoutSpec(width = 600.dp, height = 800.dp).bar)
        assertEquals(TerminalBarLayout.TwoRows, terminalLayoutSpec(width = 759.dp, height = 800.dp).bar)
    }

    @Test
    fun aWidthOf760DpHasTheSplitRowBar() {
        assertEquals(TerminalBarLayout.SplitRow, terminalLayoutSpec(width = 760.dp, height = 800.dp).bar)
    }

    @Test
    fun aHeightBelow240DpHidesTheHudAndMakesTheBarDense() {
        val spec = terminalLayoutSpec(width = 869.dp, height = 239.dp)
        assertEquals(TerminalHudLayout.Hidden, spec.hud)
        assertTrue(spec.isBarDense)
    }

    @Test
    fun aHeightOf240DpShowsTheHudWithTheUsualBar() {
        val spec = terminalLayoutSpec(width = 869.dp, height = 240.dp)
        assertEquals(TerminalHudLayout.Wide, spec.hud)
        assertFalse(spec.isBarDense)
    }

    @Test
    fun aHeightBelow240DpHidesTheCompactHudAlso() {
        assertEquals(TerminalHudLayout.Hidden, terminalLayoutSpec(width = 411.dp, height = 239.dp).hud)
        assertEquals(TerminalHudLayout.Compact, terminalLayoutSpec(width = 411.dp, height = 240.dp).hud)
    }

    @Test
    fun aNarrowBarHasOneScrollRowBelow240DpOfHeight() {
        assertEquals(TerminalBarLayout.ScrollRow, terminalLayoutSpec(width = 411.dp, height = 239.dp).bar)
        assertEquals(TerminalBarLayout.ScrollRow, terminalLayoutSpec(width = 759.dp, height = 239.dp).bar)
        assertEquals(TerminalBarLayout.TwoRows, terminalLayoutSpec(width = 411.dp, height = 240.dp).bar)
    }

    @Test
    fun aWideBarStaysASplitRowBelow240DpOfHeight() {
        assertEquals(TerminalBarLayout.SplitRow, terminalLayoutSpec(width = 760.dp, height = 239.dp).bar)
    }

    @Test
    fun aHeightBelow360DpHidesTheHudStripAndMakesTheComposerOneRow() {
        val spec = terminalLayoutSpec(width = 869.dp, height = 359.dp)
        assertFalse(spec.showsHudStrip)
        assertEquals(TerminalComposerLayout.InlineRow, spec.composer)
    }

    @Test
    fun aHeightOf360DpShowsTheHudStripAndTheComposerCard() {
        val spec = terminalLayoutSpec(width = 869.dp, height = 360.dp)
        assertTrue(spec.showsHudStrip)
        assertEquals(TerminalComposerLayout.Card, spec.composer)
    }

    @Test
    fun phoneInPortrait() {
        assertEquals(
            TerminalLayoutSpec(
                hud = TerminalHudLayout.Compact,
                showsHudStrip = true,
                bar = TerminalBarLayout.TwoRows,
                isBarDense = false,
                composer = TerminalComposerLayout.Card,
                isCompactWidth = true,
                showsFocusedPaneOnly = true,
            ),
            terminalLayoutSpec(width = 411.dp, height = 846.dp),
        )
    }

    @Test
    fun phoneInPortraitWithTheKeyboardHasTheSameLayout() {
        assertEquals(
            terminalLayoutSpec(width = 411.dp, height = 846.dp),
            terminalLayoutSpec(width = 411.dp, height = 532.dp),
        )
    }

    @Test
    fun phoneInLandscape() {
        assertEquals(
            TerminalLayoutSpec(
                hud = TerminalHudLayout.Wide,
                showsHudStrip = false,
                bar = TerminalBarLayout.SplitRow,
                isBarDense = false,
                composer = TerminalComposerLayout.InlineRow,
                isCompactWidth = false,
                showsFocusedPaneOnly = false,
            ),
            terminalLayoutSpec(width = 869.dp, height = 335.dp),
        )
    }

    @Test
    fun phoneInLandscapeWithTheKeyboardHidesTheHudAndKeepsOneKeyRow() {
        assertEquals(
            TerminalLayoutSpec(
                hud = TerminalHudLayout.Hidden,
                showsHudStrip = false,
                bar = TerminalBarLayout.SplitRow,
                isBarDense = true,
                composer = TerminalComposerLayout.InlineRow,
                isCompactWidth = false,
                showsFocusedPaneOnly = false,
            ),
            terminalLayoutSpec(width = 869.dp, height = 107.dp),
        )
    }

    @Test
    fun tabletInLandscapeKeepsItsLayoutWithAndWithoutTheKeyboard() {
        val expected = TerminalLayoutSpec(
            hud = TerminalHudLayout.Wide,
            showsHudStrip = true,
            bar = TerminalBarLayout.SplitRow,
            isBarDense = false,
            composer = TerminalComposerLayout.Card,
            isCompactWidth = false,
            showsFocusedPaneOnly = false,
        )
        assertEquals(expected, terminalLayoutSpec(width = 1280.dp, height = 728.dp))
        assertEquals(expected, terminalLayoutSpec(width = 1280.dp, height = 396.dp))
    }

    @Test
    fun tabletInPortraitHasTheLayoutOfTheTabletInLandscape() {
        assertEquals(
            terminalLayoutSpec(width = 1280.dp, height = 728.dp),
            terminalLayoutSpec(width = 800.dp, height = 1208.dp),
        )
    }
}

package com.toxicbakery.app.bison.fakeserver

import com.toxicbakery.app.bison.fakeserver.FakeLayoutNode.Leaf
import com.toxicbakery.app.bison.fakeserver.FakeLayoutNode.Split
import com.toxicbakery.app.bison.protocol.PaneSurfaceSplitDirection.Horizontal
import com.toxicbakery.app.bison.protocol.PaneSurfaceSplitDirection.Vertical
import com.toxicbakery.app.bison.protocol.SurfaceRect
import com.toxicbakery.app.bison.protocol.deriveSplitsFromLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class FakePaneLayoutTest {

    /** The tree of the seeded demo tab: pane 1 on the left, and panes 2 and 3 on the right. */
    private val demoTree = Split(Vertical, 0.56f, Leaf("p1"), Split(Horizontal, 0.52f, Leaf("p2"), Leaf("p3")))

    private fun rect(x: Int, y: Int, width: Int, height: Int) =
        SurfaceRect(x.toUShort(), y.toUShort(), width.toUShort(), height.toUShort())

    @Test
    fun defaultTreePutsThePanesInARow() {
        assertNull(fakeLayoutOf(emptyList()))
        assertEquals(Leaf("a"), fakeLayoutOf(listOf("a")))
        assertEquals(
            Split(Vertical, 0.5f, Leaf("a"), Split(Vertical, 0.5f, Leaf("b"), Leaf("c"))),
            fakeLayoutOf(listOf("a", "b", "c")),
        )
    }

    @Test
    fun paneIdsAreInTheOrderOfTheTree() {
        assertEquals(listOf("p1", "p2", "p3"), demoTree.paneIds())
        assertEquals(listOf("a"), Leaf("a").paneIds())
    }

    @Test
    fun splitDividesOnePane() {
        assertEquals(
            Split(Vertical, 0.56f, Leaf("p1"), Split(Horizontal, 0.52f, Split(Vertical, 0.4f, Leaf("p2"), Leaf("p4")), Leaf("p3"))),
            demoTree.withSplit("p2", "p4", Vertical, 0.4f),
        )
        assertEquals(Split(Horizontal, 0.5f, Leaf("a"), Leaf("b")), Leaf("a").withSplit("a", "b", Horizontal, 0.5f))
        assertEquals(demoTree, demoTree.withSplit("missing", "p4", Vertical, 0.5f))
    }

    @Test
    fun closedPaneGivesItsAreaToTheOtherNodeOfItsSplit() {
        assertEquals(Split(Vertical, 0.56f, Leaf("p1"), Leaf("p3")), demoTree.withoutPane("p2"))
        assertEquals(Split(Vertical, 0.56f, Leaf("p1"), Leaf("p2")), demoTree.withoutPane("p3"))
        assertEquals(Split(Horizontal, 0.52f, Leaf("p2"), Leaf("p3")), demoTree.withoutPane("p1"))
        assertEquals(demoTree, demoTree.withoutPane("missing"))
        assertNull(Leaf("a").withoutPane("a"))
        assertEquals(Leaf("a"), Leaf("a").withoutPane("b"))
    }

    @Test
    fun siblingIsTheOtherNodeOfTheSplit() {
        assertEquals(Split(Horizontal, 0.52f, Leaf("p2"), Leaf("p3")), demoTree.siblingOf("p1"))
        assertEquals(Leaf("p3"), demoTree.siblingOf("p2"))
        assertEquals(Leaf("p2"), demoTree.siblingOf("p3"))
        assertNull(demoTree.siblingOf("missing"))
        assertNull(Leaf("a").siblingOf("a"))
    }

    @Test
    fun ratioChangesOnlyTheSplitAtThePath() {
        assertEquals(
            Split(Vertical, 0.7f, Leaf("p1"), Split(Horizontal, 0.52f, Leaf("p2"), Leaf("p3"))),
            demoTree.withRatio(emptyList(), 0.7f),
        )
        assertEquals(
            Split(Vertical, 0.56f, Leaf("p1"), Split(Horizontal, 0.3f, Leaf("p2"), Leaf("p3"))),
            demoTree.withRatio(listOf(true), 0.3f),
        )
        // These paths go to a pane, not to a split.
        assertEquals(demoTree, demoTree.withRatio(listOf(false), 0.3f))
        assertEquals(demoTree, demoTree.withRatio(listOf(true, true), 0.3f))
        val leaf = Leaf("a")
        assertSame(leaf, leaf.withRatio(emptyList(), 0.3f))
    }

    @Test
    fun splitRectKeepsOneCellForTheDivider() {
        assertEquals(
            rect(0, 0, 67, 36) to rect(68, 0, 52, 36),
            splitRect(rect(0, 0, 120, 36), Vertical, 0.56f),
        )
        assertEquals(
            rect(68, 0, 52, 19) to rect(68, 20, 52, 16),
            splitRect(rect(68, 0, 52, 36), Horizontal, 0.52f),
        )
    }

    @Test
    fun splitRectGivesEachAreaAMinimumOfOneCell() {
        // The ratio has the limits 0.1 and 0.9.
        assertEquals(rect(0, 0, 2, 5) to rect(3, 0, 17, 5), splitRect(rect(0, 0, 20, 5), Vertical, 0f))
        assertEquals(rect(0, 0, 18, 5) to rect(19, 0, 1, 5), splitRect(rect(0, 0, 20, 5), Vertical, 1f))
        // Three cells are the minimum for two areas and a divider.
        assertEquals(rect(4, 0, 1, 5) to rect(6, 0, 1, 5), splitRect(rect(4, 0, 3, 5), Vertical, 0.5f))
        // Two cells have no space for a divider. One cell gives two areas that overlap.
        assertEquals(rect(4, 2, 6, 1) to rect(4, 3, 6, 1), splitRect(rect(4, 2, 6, 2), Horizontal, 0.5f))
        assertEquals(rect(4, 2, 6, 1) to rect(4, 2, 6, 1), splitRect(rect(4, 2, 6, 1), Horizontal, 0.5f))
    }

    @Test
    fun layoutSnapshotGivesTheAreaOfEachPaneAndEachSplit() {
        val full = rect(0, 0, 120, 36)

        val layout = demoTree.toLayoutSnapshot(workspaceId = "w1", tabId = "w1:t1", bounds = full, focusedPaneId = "p3")

        assertEquals("w1", layout.workspaceId)
        assertEquals("w1:t1", layout.tabId)
        assertEquals(false, layout.zoomed)
        assertEquals(listOf("p1", "p2", "p3"), layout.panes.map { it.paneId })
        assertEquals(
            listOf(rect(0, 0, 67, 36), rect(68, 0, 52, 19), rect(68, 20, 52, 16)),
            layout.panes.map { it.rect },
        )
        assertEquals(listOf(false, false, true), layout.panes.map { it.focused })
        assertEquals(listOf("s0:root", "s1:r"), layout.splits.map { it.id })
        assertEquals(listOf(full, rect(68, 0, 52, 36)), layout.splits.map { it.rect })
        assertEquals(listOf(Vertical, Horizontal), layout.splits.map { it.direction })
        assertEquals(listOf(0.56f, 0.52f), layout.splits.map { it.ratio })
    }

    @Test
    fun dividerOfEachSplitIsBetweenItsTwoAreas() {
        val layout = demoTree.toLayoutSnapshot("w1", "w1:t1", rect(0, 0, 120, 36), focusedPaneId = null)

        val splits = deriveSplitsFromLayout(layout)

        // The divider is in the free column or row that splitRect keeps between the two areas.
        assertEquals(listOf(rect(67, 0, 1, 36), rect(68, 19, 52, 1)), splits.map { it.hitRect })
        assertEquals(listOf(emptyList(), listOf(true)), splits.map { it.path })
    }

    @Test
    fun splitIdHasTheDepthAndThePathOfTheSplit() {
        val tree = Split(
            Vertical,
            0.5f,
            Split(Horizontal, 0.5f, Leaf("a"), Split(Vertical, 0.5f, Leaf("b"), Leaf("c"))),
            Leaf("d"),
        )

        val layout = tree.toLayoutSnapshot("w1", "w1:t1", rect(0, 0, 80, 24), focusedPaneId = null)

        assertEquals(listOf("s0:root", "s1:l", "s2:lr"), layout.splits.map { it.id })
        assertEquals(
            listOf(emptyList(), listOf(false), listOf(false, true)),
            deriveSplitsFromLayout(layout).map { it.path },
        )
    }

    @Test
    fun singlePaneGetsTheFullArea() {
        val full = rect(0, 0, 80, 24)

        val layout = Leaf("a").toLayoutSnapshot("w1", "w1:t1", full, focusedPaneId = "a")

        assertEquals(listOf(full), layout.panes.map { it.rect })
        assertEquals(emptyList(), layout.splits)
    }
}

package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.workspace.NameTarget
import com.toxicbakery.app.bison.common.screen.workspace.automaticGroupName
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Tests the names that the name dialog accepts, and the automatic name of a new group. */
class NameTargetTest {

    @Test
    fun aNewGroupAndANewTabAcceptNoName() {
        assertTrue(NameTarget.NewGroup(automaticName = "space-1").accepts(""))
        assertTrue(NameTarget.NewTab.accepts(""))
    }

    @Test
    fun aRenameStartsWithTheCurrentNameAndRefusesABlankName() {
        val targets = listOf(
            NameTarget.Group(workspaceId = "w1", currentName = "main"),
            NameTarget.Tab(tabId = "w1:t1", currentName = "main"),
        )
        targets.forEach { target ->
            assertEquals("main", target.initialName)
            assertTrue(target.accepts("build"))
            assertFalse(target.accepts(""))
            assertFalse(target.accepts("  "))
        }
    }

    @Test
    fun theAutomaticGroupNameIsTheFirstFreeNameAfterTheNumberOfGroups() {
        assertEquals("space-1", automaticGroupName(emptyList()))
        assertEquals("space-3", automaticGroupName(workspaces("main", "build")))
        // The user closed space-2, so the number of groups plus one is a name in use.
        assertEquals("space-4", automaticGroupName(workspaces("main", "space-3")))
    }

    private fun workspaces(vararg labels: String): List<ClientShellWorkspace> =
        labels.mapIndexed { index, label -> ClientShellWorkspace(workspaceId = "w$index", label = label) }
}

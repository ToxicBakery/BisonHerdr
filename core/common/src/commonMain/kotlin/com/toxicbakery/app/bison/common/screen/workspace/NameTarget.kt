package com.toxicbakery.app.bison.common.screen.workspace

import androidx.compose.runtime.Immutable
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace

/** The thing that gets its name from the name dialog. A "group" of the UI is a workspace of Herdr. */
@Immutable
sealed interface NameTarget {

    /** The text of the name field when the dialog opens. */
    val initialName: String get() = ""

    /** Returns true when the user can submit [name]. */
    fun accepts(name: String): Boolean

    /** A group that the dialog makes. With no name from the user, the group gets [automaticName]. */
    data class NewGroup(val automaticName: String) : NameTarget {
        override fun accepts(name: String): Boolean = true
    }

    /** A tab that the dialog makes. With no name from the user, Herdr uses the number of the tab as its name. */
    data object NewTab : NameTarget {
        override fun accepts(name: String): Boolean = true
    }

    /** A group that gets a new name. */
    data class Group(val workspaceId: String, val currentName: String) : NameTarget {
        override val initialName: String get() = currentName

        // Herdr accepts a blank name, and the group then has no label in the HUD.
        override fun accepts(name: String): Boolean = name.isNotBlank()
    }

    /** A tab that gets a new name. */
    data class Tab(val tabId: String, val currentName: String) : NameTarget {
        override val initialName: String get() = currentName

        override fun accepts(name: String): Boolean = name.isNotBlank()
    }
}

/** Returns the first free name `space-<n>` for a new group. The first `<n>` is the number of [workspaces] plus one. */
fun automaticGroupName(workspaces: List<ClientShellWorkspace>): String {
    val usedNames = workspaces.mapTo(HashSet()) { it.label }
    return generateSequence(workspaces.size + 1) { it + 1 }
        .map { "space-$it" }
        .first { it !in usedNames }
}

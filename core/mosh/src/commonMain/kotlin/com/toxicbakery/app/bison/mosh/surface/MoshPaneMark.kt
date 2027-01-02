package com.toxicbakery.app.bison.mosh.surface

/**
 * The Mosh transport mark of one pane (decision 6).
 */
enum class MoshPaneMark {
    /** The pane gets frames from a live Mosh session and locks the pane size on Herdr. */
    Mosh,

    /** Another attach client holds the pane, so the app uses `pane.read`. */
    InUseElsewhere,

    /** The machine reached its 8-session Mosh limit, so the app uses `pane.read`. */
    OverLimit,

    /** UDP replies stopped after a network change, so the app uses `pane.read`. */
    UdpBlocked,

    /** Mosh attach or restart failed, so the app uses `pane.read`. */
    Failed,

    /** The server did not acknowledge some Mosh keys before a session stop or switch. */
    NotConfirmed,
}

/**
 * The mark state of one pane in a composed Mosh surface frame.
 *
 * A pane can hold a primary [mark] such as [MoshPaneMark.UdpBlocked] together with a positive [unconfirmedCount]
 * when Mosh keys had no acknowledgment at the switch (decision 6, D4 step 2).
 */
data class MoshPaneMarkInfo(
    val mark: MoshPaneMark,
    val unconfirmedCount: Int = 0,
    val reason: String? = null,
) {
    init {
        require(unconfirmedCount >= 0) { "The unconfirmed count $unconfirmedCount is negative." }
    }

    /** True when the pane has keys that the server did not acknowledge. */
    val hasUnconfirmedKeys: Boolean
        get() = mark == MoshPaneMark.NotConfirmed || unconfirmedCount > 0

    /** The active marks of the pane, including [MoshPaneMark.NotConfirmed] when [unconfirmedCount] is positive. */
    val activeMarks: Set<MoshPaneMark>
        get() = if (unconfirmedCount > 0 && mark != MoshPaneMark.NotConfirmed) {
            setOf(mark, MoshPaneMark.NotConfirmed)
        } else {
            setOf(mark)
        }
}

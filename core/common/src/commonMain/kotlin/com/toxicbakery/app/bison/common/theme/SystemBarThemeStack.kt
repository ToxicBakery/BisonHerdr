package com.toxicbakery.app.bison.common.theme

import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Holds the themes that are in the composition. The platform reads [isDark] and gives the icons of the system bars
 * a color that shows on the visible theme.
 *
 * Each [BisonTheme] adds one entry while it is in the composition. A theme of a screen is inside the theme of the
 * app, so its entry comes later. Thus the last entry is the theme of the visible screen, and the last entry wins.
 * For example, the terminal screen can show the theme of its host, and that theme wins while the screen shows.
 *
 * The values are snapshot state, so a composable that reads [isDark] composes again after a change.
 *
 * @param defaultIsDark The value of [isDark] while the stack has no entry.
 */
@Stable
class SystemBarThemeStack(private val defaultIsDark: Boolean = true) {

    private val entries = mutableStateListOf<Entry>()

    /** True when the visible theme is dark. The system bars then need light icons. */
    val isDark: Boolean
        get() = entries.lastOrNull()?.isDark ?: defaultIsDark

    /** Adds [entry] as the last entry. An entry that is already in the stack keeps its position. */
    fun add(entry: Entry) {
        if (entry !in entries) entries.add(entry)
    }

    /** Removes [entry]. The entry before it, if there is one, wins again. */
    fun remove(entry: Entry) {
        entries.remove(entry)
    }

    /**
     * One theme in the stack. Change [isDark] when the theme changes. The entry keeps its position in the stack, so
     * a change of the app theme does not win against the theme of the visible screen.
     */
    @Stable
    class Entry(isDark: Boolean) {
        var isDark: Boolean by mutableStateOf(isDark)
    }
}

/**
 * The [SystemBarThemeStack] of the window. The value is null when the platform does not change the system bars
 * (a preview or a test).
 */
val LocalSystemBarThemeStack = staticCompositionLocalOf<SystemBarThemeStack?> { null }

/**
 * False in a screen that goes out of view. A [BisonTheme] in that screen then has no entry in the
 * [SystemBarThemeStack], so the theme of the screen that comes into view sets the icons of the system bars.
 * This applies also during a back gesture, while the two screens show.
 */
val LocalSystemBarThemeEnabled = compositionLocalOf { true }

package com.toxicbakery.app.bison.common.composable

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.Composable

/**
 * The window insets of a screen.
 *
 * The activity draws from edge to edge and applies no insets. The root of each screen draws its background on the
 * full window, so that the color of the theme shows behind the system bars and in the display cutout. The root then
 * applies these insets one time:
 *
 * - A `Scaffold` screen gives [content] as `contentWindowInsets` and [topBar] as the `windowInsets` of its top bar.
 *   Its content applies the `innerPadding` and then `consumeWindowInsets(innerPadding)`.
 * - A screen with no `Scaffold` applies `windowInsetsPadding(ScreenInsets.content)` after its background.
 *
 * The insets include the system bars, the display cutout, and the software keyboard. The root consumes them, so
 * `imePadding()` in a child gives zero. Do not add `imePadding()` or a different insets padding in a child.
 * To know if the keyboard is open, read `WindowInsets.ime`. The consumption does not change that value.
 */
object ScreenInsets {

    /** The insets of the content of a screen: all sides of the safe drawing area, with the software keyboard. */
    val content: WindowInsets
        @Composable get() = WindowInsets.safeDrawing

    /**
     * The insets of the top bar of a screen. The background of the bar fills the status bar area and the display
     * cutout, and the content of the bar stays out of them.
     */
    val topBar: WindowInsets
        @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
}

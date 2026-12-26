package com.toxicbakery.app.bison.common.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.AutoClearFocusBehavior
import androidx.compose.ui.platform.LocalView

@Composable
internal actual fun KeepFocusOnMousePress() {
    val view = LocalView.current
    DisposableEffect(view) {
        val composeView = view.parent as? AbstractComposeView
        val behavior = composeView?.autoClearFocusBehavior
        composeView?.autoClearFocusBehavior = AutoClearFocusBehavior.None
        onDispose {
            if (behavior != null) composeView.autoClearFocusBehavior = behavior
        }
    }
}

package com.toxicbakery.app.bison.common.platform

import androidx.compose.runtime.Composable

/** A desktop computer has no software keyboard that can open. */
@Composable
internal actual fun KeepFocusOnMousePress() = Unit

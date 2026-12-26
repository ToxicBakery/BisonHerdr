package com.toxicbakery.app.bison.common.platform

import androidx.compose.runtime.Composable

@Composable
internal actual fun TerminalInputMethod(content: @Composable () -> Unit) = content()

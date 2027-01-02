package com.toxicbakery.app.bison

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.toxicbakery.app.bison.common.theme.BisonTheme
import com.toxicbakery.app.bison.common.theme.BisonThemes
import com.toxicbakery.app.bison.store.AppSettingsStore
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.kodein.di.compose.rememberInstance

@Composable
fun AppTheme(
    content: @Composable () -> Unit,
) {
    val appSettingsStore: AppSettingsStore by rememberInstance()
    val themeId by remember(appSettingsStore) {
        appSettingsStore.settings.map { it.themeId }.distinctUntilChanged()
    }.collectAsState(initial = remember(appSettingsStore) { currentThemeId(appSettingsStore) })
    val palette = remember(themeId) { BisonThemes.byId(themeId) }

    BisonTheme(
        palette = palette,
        content = content,
    )
}

private fun currentThemeId(appSettingsStore: AppSettingsStore): String =
    appSettingsStore.settings.value.themeId

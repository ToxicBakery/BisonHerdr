package com.toxicbakery.app.bison.common.platform

import android.content.ClipData
import androidx.compose.ui.platform.ClipEntry

internal actual fun plainTextClipEntry(label: String, text: String): ClipEntry =
    ClipEntry(ClipData.newPlainText(label, text))

// `coerceToText` also reads the content of a URI, which can be a large file. The text of the clip is sufficient.
internal actual fun ClipEntry.plainTextOrNull(): String? =
    (0 until clipData.itemCount)
        .mapNotNull { clipData.getItemAt(it).text }
        .takeIf { it.isNotEmpty() }
        ?.joinToString("\n")

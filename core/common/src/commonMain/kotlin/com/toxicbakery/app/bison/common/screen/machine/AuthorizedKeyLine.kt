package com.toxicbakery.app.bison.common.screen.machine

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import com.toxicbakery.app.bison.common.platform.plainTextClipEntry
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.key_step_authorized_keys_hint
import com.toxicbakery.app.bison.resources.key_step_clip_label
import com.toxicbakery.app.bison.resources.key_step_copied
import com.toxicbakery.app.bison.resources.key_step_copy_public_key
import com.toxicbakery.app.bison.resources.machine_key_error_algorithm_not_supported
import com.toxicbakery.app.bison.resources.machine_key_error_no_secure_lock_screen
import com.toxicbakery.app.bison.resources.machine_key_error_other
import com.toxicbakery.app.bison.ssh.KeyCreationFailure
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Shows the `authorized_keys` line [publicKeyLine] with a button that copies it to the clipboard, so that the user
 * can add it to `~/.ssh/authorized_keys` on the host. The line is a public key. It contains no secret.
 *
 * The function adds three elements to the column of the caller. [lineTag] and [copyTag] are the test tags of the
 * line and of the button. [copyLabel] is the text of the button before the copy.
 */
@Composable
internal fun AuthorizedKeyLine(
    publicKeyLine: String,
    lineTag: String,
    copyTag: String,
    copyLabel: String = stringResource(Res.string.key_step_copy_public_key),
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val clipLabel = stringResource(Res.string.key_step_clip_label)
    var copied by remember(publicKeyLine) { mutableStateOf(false) }

    Text(
        text = stringResource(Res.string.key_step_authorized_keys_hint),
        style = MaterialTheme.typography.bodySmall,
    )
    SelectionContainer {
        Text(
            text = publicKeyLine,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.fillMaxWidth().testTag(lineTag),
        )
    }
    Button(
        onClick = {
            scope.launch {
                clipboard.setClipEntry(plainTextClipEntry(label = clipLabel, text = publicKeyLine))
                copied = true
            }
        },
        modifier = Modifier.testTag(copyTag),
    ) {
        Text(if (copied) stringResource(Res.string.key_step_copied) else copyLabel)
    }
}

/** Returns the text that tells the user why the device key store did not make the key. */
@Composable
internal fun keyCreationFailureText(failure: KeyCreationFailure): String =
    when (failure) {
        KeyCreationFailure.NoSecureLockScreen -> stringResource(Res.string.machine_key_error_no_secure_lock_screen)
        is KeyCreationFailure.AlgorithmNotSupported ->
            stringResource(Res.string.machine_key_error_algorithm_not_supported, failure.algorithm.sshKeyType)
        is KeyCreationFailure.Other -> stringResource(Res.string.machine_key_error_other, failure.detail)
    }

package com.toxicbakery.app.bison.common.screen.workspace.composable

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import com.toxicbakery.app.bison.common.screen.workspace.NameTarget
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.common_cancel
import com.toxicbakery.app.bison.resources.name_dialog_create
import com.toxicbakery.app.bison.resources.name_dialog_name
import com.toxicbakery.app.bison.resources.name_dialog_name_optional
import com.toxicbakery.app.bison.resources.name_dialog_new_group_title
import com.toxicbakery.app.bison.resources.name_dialog_new_tab_title
import com.toxicbakery.app.bison.resources.name_dialog_rename
import com.toxicbakery.app.bison.resources.name_dialog_rename_title
import org.jetbrains.compose.resources.stringResource

/**
 * Asks for the name of a new group or tab, or for the new name of a group or tab.
 *
 * The name field has the focus when the dialog opens, and its text is selected. Thus the user can type at once, and
 * Enter submits the name. The dialog has its own window, so it needs no window insets from the screen.
 */
@Composable
fun NameDialog(
    target: NameTarget,
    onSubmit: (name: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var field by remember(target) {
        val name = target.initialName
        mutableStateOf(TextFieldValue(text = name, selection = TextRange(0, name.length)))
    }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(target) { focusRequester.requestFocus() }

    val canSubmit = target.accepts(field.text)
    val isNew = target is NameTarget.NewGroup || target is NameTarget.NewTab
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("nameDialog"),
        title = {
            Text(
                text = when (target) {
                    is NameTarget.NewGroup -> stringResource(Res.string.name_dialog_new_group_title)
                    NameTarget.NewTab -> stringResource(Res.string.name_dialog_new_tab_title)
                    is NameTarget.Group -> stringResource(Res.string.name_dialog_rename_title, target.currentName)
                    is NameTarget.Tab -> stringResource(Res.string.name_dialog_rename_title, target.currentName)
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            OutlinedTextField(
                value = field,
                onValueChange = { field = it },
                label = {
                    Text(
                        stringResource(
                            if (isNew) Res.string.name_dialog_name_optional else Res.string.name_dialog_name
                        )
                    )
                },
                placeholder = (target as? NameTarget.NewGroup)?.let { { Text(it.automaticName) } },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (canSubmit) onSubmit(field.text) }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .testTag("nameDialogField"),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onSubmit(field.text) },
                enabled = canSubmit,
                modifier = Modifier.testTag("nameDialogConfirm"),
            ) {
                Text(stringResource(if (isNew) Res.string.name_dialog_create else Res.string.name_dialog_rename))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.common_cancel))
            }
        },
    )
}

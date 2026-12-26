package com.toxicbakery.app.bison.common.composable

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

/** Test tag of the confirm button of [ConfirmationDialog]. */
const val CONFIRMATION_DIALOG_CONFIRM_TAG: String = "confirmationDialogConfirm"

/** Test tag of the dismiss button of [ConfirmationDialog]. */
const val CONFIRMATION_DIALOG_DISMISS_TAG: String = "confirmationDialogDismiss"

/**
 * Asks the user to confirm an action before the app does it.
 *
 * The dialog has its own window, so it needs no window insets from the screen. Show it only while the question is
 * open: the caller keeps the state and removes the dialog in [onConfirm] and in [onDismiss].
 *
 * @param title The question in a few words.
 * @param message The result of the action, in one or two sentences.
 * @param confirmLabel The label of the button that does the action. Use the verb of the action, for example "Delete".
 * @param dismissLabel The label of the button that keeps the current state, for example "Cancel".
 * @param onConfirm Called when the user confirms the action.
 * @param onDismiss Called when the user selects the dismiss button, goes back, or touches outside the dialog.
 * @param modifier The modifier of the dialog. Give a test tag here.
 * @param destructive True when the action removes data or closes a session. The confirm label then has the error
 *   color of the theme.
 */
@Composable
fun ConfirmationDialog(
    title: String,
    message: String,
    confirmLabel: String,
    dismissLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    destructive: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = modifier,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag(CONFIRMATION_DIALOG_CONFIRM_TAG),
            ) {
                Text(
                    text = confirmLabel,
                    color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag(CONFIRMATION_DIALOG_DISMISS_TAG),
            ) {
                Text(dismissLabel)
            }
        },
    )
}

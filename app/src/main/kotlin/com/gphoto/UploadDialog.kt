package com.gphoto

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.gphoto.core.FailureReason

@Composable
internal fun UploadDialog(incoming: IncomingPhotos?, state: PhotoState, model: PhotoViewModel) {
    when (incoming) {
        is IncomingPhotos.Review -> {
            if (state.busy != null || state.pendingExport != null ||
                state.screen in listOf(Screen.Login, Screen.Verification)
            ) return
            val signedIn = state.screen == Screen.Cloud
            val accessIssue = state.feedback?.takeIf { signedIn &&
                it.reason in setOf(FailureReason.ApprovalRequired, FailureReason.WebAccess)
            }
            AlertDialog(
                onDismissRequest = model::dismissIncomingPhotos,
                title = { Text(stringResource(R.string.upload_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val count = incoming.uris.size
                        Text(pluralStringResource(R.plurals.upload_review_count, count, count))
                        Text(stringResource(R.string.upload_limits))
                        if (!signedIn) Text(stringResource(R.string.upload_sign_in_required))
                        accessIssue?.let { FeedbackCard(it) }
                    }
                },
                dismissButton = { TextButton(onClick = model::dismissIncomingPhotos) { Text(stringResource(R.string.cancel)) } },
                confirmButton = {
                    when {
                        accessIssue != null -> TextButton(onClick = model::approve) { Text(stringResource(R.string.approve)) }
                        signedIn -> TextButton(onClick = model::uploadIncomingPhotos) { Text(stringResource(R.string.upload_confirm)) }
                        else -> TextButton(onClick = model::signInForUpload) { Text(stringResource(R.string.sign_in)) }
                    }
                },
            )
        }
        is IncomingPhotos.Progress -> AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text(stringResource(R.string.upload_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.upload_progress, incoming.current, incoming.total))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {},
        )
        is IncomingPhotos.Result -> AlertDialog(
            onDismissRequest = model::dismissIncomingPhotos,
            title = { Text(stringResource(R.string.upload_result)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.upload_summary, incoming.uploaded, incoming.duplicates, incoming.skipped))
                    if (incoming.uploaded > 0) Text(stringResource(R.string.upload_indexing))
                    incoming.importProblem?.let { Text(stringResource(it.message)) }
                    incoming.failure?.let {
                        val pending = incoming.total - incoming.uploaded - incoming.duplicates - incoming.skipped
                        Text(pluralStringResource(R.plurals.upload_not_confirmed, pending, pending))
                        FeedbackCard(it)
                    }
                }
            },
            dismissButton = if (incoming.uploaded > 0 && state.screen == Screen.Cloud) {
                {
                    TextButton(onClick = {
                        model.dismissIncomingPhotos()
                        model.refresh()
                    }) { Text(stringResource(R.string.upload_refresh)) }
                }
            } else null,
            confirmButton = {
                TextButton(onClick = model::dismissIncomingPhotos) { Text(stringResource(R.string.close)) }
            },
        )
        null -> Unit
    }
}

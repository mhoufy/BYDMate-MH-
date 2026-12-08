package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.bydmate.app.R
import com.bydmate.app.diagnostics.GitHubDiagnostics
import com.bydmate.app.ui.theme.CardSurfaceElevated
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A check's result, scrollable, with "Send to GitHub" (personal build). */
@Composable
internal fun DiagnosticDialog(title: String, topic: String, text: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
        dismissButton = {
            TextButton(
                enabled = !sending,
                onClick = {
                    sending = true
                    scope.launch {
                        status = withContext(Dispatchers.IO) { GitHubDiagnostics.upload(context, topic, text) }
                        sending = false
                    }
                },
            ) { Text(stringResource(R.string.settings_diag_send)) }
        },
        title = { Text(title) },
        text = {
            Box(Modifier.verticalScroll(rememberScrollState())) {
                Column {
                    status?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 8.dp))
                    }
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
    )
}

/** Where diagnostics go: the GitHub token (limited to the one repository) and the repository. */
@Composable
internal fun GitHubDiagnosticsCard() {
    val context = LocalContext.current
    var token by remember { mutableStateOf(GitHubDiagnostics.token(context)) }
    var repo by remember { mutableStateOf(GitHubDiagnostics.repo(context)) }
    var saved by remember { mutableStateOf(false) }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(stringResource(R.string.settings_diag_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.settings_diag_desc),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
            )
            OutlinedTextField(
                value = token,
                onValueChange = { token = it; saved = false },
                label = { Text(stringResource(R.string.settings_diag_token)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = repo,
                onValueChange = { repo = it; saved = false },
                label = { Text(stringResource(R.string.settings_diag_repo)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            SettingActionRow(
                title = if (saved) stringResource(R.string.settings_diag_saved) else "",
                buttonLabel = stringResource(R.string.settings_diag_save),
                onClick = {
                    GitHubDiagnostics.save(context, token, repo)
                    saved = true
                },
            )
        }
    }
}

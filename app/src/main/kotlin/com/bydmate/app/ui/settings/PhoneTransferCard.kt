package com.bydmate.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.bydmate.app.R
import com.bydmate.app.diagnostics.GitHubDiagnostics
import com.bydmate.app.keypage.AndroidCarLanAddressSource
import com.bydmate.app.transfer.PhoneTransfer
import com.bydmate.app.ui.components.QrCode
import com.bydmate.app.ui.theme.CardSurfaceElevated
import java.io.File

/** Phone transfer: a page on the car's Wi-Fi for sending text and files from a phone. */
@Composable
internal fun PhoneTransferCard() {
    val context = LocalContext.current
    val state by PhoneTransfer.state.collectAsState()
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(stringResource(R.string.settings_transfer_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.settings_transfer_desc),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
            SettingActionRow(
                title = when {
                    state.running -> stringResource(R.string.settings_transfer_running)
                    state.message == "no_network" -> stringResource(R.string.settings_transfer_no_network)
                    else -> ""
                },
                buttonLabel = stringResource(
                    if (state.running) R.string.settings_transfer_stop else R.string.settings_transfer_start,
                ),
                onClick = {
                    if (state.running) {
                        PhoneTransfer.stop()
                    } else {
                        PhoneTransfer.start(context, AndroidCarLanAddressSource(context.applicationContext).current())
                    }
                },
            )
            state.url?.let { url ->
                QrCode(text = url, modifier = Modifier.size(220.dp).align(Alignment.CenterHorizontally))
                Text(
                    url,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 8.dp).align(Alignment.CenterHorizontally),
                )
            }
            if (state.message == "github_saved") {
                Text(
                    stringResource(R.string.settings_transfer_github_saved),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            state.lastText?.let { text ->
                SettingDivider()
                Text(stringResource(R.string.settings_transfer_text_received), style = MaterialTheme.typography.bodyMedium)
                Text(text.take(500), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                SettingActionRow(
                    title = "",
                    buttonLabel = stringResource(R.string.settings_transfer_copy),
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("BYDMate", text))
                    },
                    secondButtonLabel = stringResource(R.string.settings_transfer_use_github),
                    onSecondClick = {
                        GitHubDiagnostics.save(context, text, GitHubDiagnostics.repo(context))
                        PhoneTransfer.clearText()
                    },
                )
            }
            if (state.received.isNotEmpty()) {
                SettingDivider()
                Text(stringResource(R.string.settings_transfer_files), style = MaterialTheme.typography.bodyMedium)
                PhoneTransfer.listFiles().take(8).forEach { f ->
                    SettingActionRow(
                        title = f.name,
                        buttonLabel = stringResource(
                            if (f.name.endsWith(".apk", true)) R.string.settings_transfer_install else R.string.settings_transfer_open,
                        ),
                        onClick = { openFile(context, f) },
                    )
                }
            }
        }
    }
}

private fun openFile(context: Context, file: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val type = if (file.name.endsWith(".apk", true)) {
            "application/vnd.android.package-archive"
        } else {
            context.contentResolver.getType(uri) ?: "*/*"
        }
        context.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

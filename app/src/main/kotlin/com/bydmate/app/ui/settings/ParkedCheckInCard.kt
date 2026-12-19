package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bydmate.app.R
import com.bydmate.app.parked.ParkedCheckIn
import com.bydmate.app.ui.theme.CardSurfaceElevated

/** Parked check-ins (experiment): wake the head unit every 15 min while parked and report. */
@Composable
internal fun ParkedCheckInCard() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(ParkedCheckIn.enabled(context)) }
    var log by remember { mutableStateOf<String?>(null) }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(stringResource(R.string.settings_parked_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.settings_parked_desc),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_parked_enable),
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    ParkedCheckIn.setEnabled(context, it)
                },
                traceId = "parked_checkin",
            )
            SettingActionRow(
                title = stringResource(R.string.settings_parked_log),
                buttonLabel = stringResource(R.string.settings_parked_log_button),
                onClick = { log = ParkedCheckIn.recent(context) },
            )
        }
    }
    log?.let { text ->
        DiagnosticDialog(
            title = stringResource(R.string.settings_parked_title),
            topic = "parked-checkins",
            text = text,
            onDismiss = { log = null },
        )
    }
}

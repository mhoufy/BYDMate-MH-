package com.bydmate.app.ui.settings

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bydmate.app.R
import com.bydmate.app.speaker.ExternalSpeaker
import com.bydmate.app.speaker.MusicRhythm
import com.bydmate.app.ui.theme.CardSurfaceElevated
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings > Sounds (personal build): everything sound-related in one place. */
@Composable
internal fun SoundsSection() {
    MusicRhythmCard()
    ExternalSpeakerCard()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusicRhythmCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences(ExternalSpeaker.PREFS, android.content.Context.MODE_PRIVATE) }
    var enabled by remember { mutableStateOf(prefs.getBoolean(MusicRhythm.KEY_ENABLED, false)) }
    var feed by remember { mutableStateOf(prefs.getBoolean(MusicRhythm.KEY_FEED, false)) }
    var result by remember { mutableStateOf<String?>(null) }
    var mode by remember { mutableStateOf(prefs.getString(MusicRhythm.KEY_MODE, MusicRhythm.MODE_SPECTRUM) ?: MusicRhythm.MODE_SPECTRUM) }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(stringResource(R.string.settings_rhythm_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.settings_rhythm_desc),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_rhythm_enable),
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    prefs.edit().putBoolean(MusicRhythm.KEY_ENABLED, it).apply()
                    if (it) {
                        micPermission.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        ExternalSpeaker.instance?.rhythm?.let { r -> scope.launch(Dispatchers.IO) { r.release() } }
                    }
                },
                traceId = "music_rhythm",
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_rhythm_feed),
                description = stringResource(R.string.settings_rhythm_feed_desc),
                checked = feed,
                onCheckedChange = {
                    feed = it
                    prefs.edit().putBoolean(MusicRhythm.KEY_FEED, it).apply()
                    // Takes effect on the next start: restart a running rhythm.
                    ExternalSpeaker.instance?.rhythm?.let { r ->
                        if (r.running) scope.launch(Dispatchers.IO) { r.stop() }
                    }
                },
                enabled = enabled,
                traceId = "music_rhythm_feed",
            )
            if (enabled && feed) {
                Text(
                    stringResource(R.string.settings_rhythm_mode),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 4.dp),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf(
                        MusicRhythm.MODE_SPECTRUM to R.string.settings_rhythm_mode_spectrum,
                        MusicRhythm.MODE_BEAT to R.string.settings_rhythm_mode_beat,
                        MusicRhythm.MODE_BASS to R.string.settings_rhythm_mode_bass,
                        MusicRhythm.MODE_TREBLE to R.string.settings_rhythm_mode_treble,
                    ).forEach { (key, label) ->
                        FilterChip(
                            selected = mode == key,
                            onClick = { mode = key; prefs.edit().putString(MusicRhythm.KEY_MODE, key).apply() },
                            label = { Text(stringResource(label)) },
                        )
                    }
                }
            }
            SettingActionRow(
                title = stringResource(R.string.settings_rhythm_release),
                description = stringResource(R.string.settings_rhythm_release_desc),
                buttonLabel = stringResource(R.string.settings_rhythm_release_button),
                onClick = {
                    scope.launch {
                        result = withContext(Dispatchers.IO) {
                            ExternalSpeaker.instance?.rhythm?.release() ?: "BYDMate's service is not running."
                        }
                    }
                },
            )
            SettingActionRow(
                title = stringResource(R.string.settings_rhythm_check),
                buttonLabel = stringResource(R.string.settings_rhythm_check_button),
                onClick = {
                    scope.launch {
                        result = withContext(Dispatchers.IO) {
                            ExternalSpeaker.instance?.rhythm?.check() ?: "BYDMate's service is not running."
                        }
                    }
                },
            )
        }
    }
    result?.let { text ->
        DiagnosticDialog(
            title = stringResource(R.string.settings_rhythm_title),
            topic = "music-rhythm",
            text = text,
            onDismiss = { result = null },
        )
    }
}

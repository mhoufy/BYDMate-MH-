package com.bydmate.app.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import com.bydmate.app.R
import com.bydmate.app.speaker.ExternalSpeaker
import com.bydmate.app.ui.theme.CardSurfaceElevated
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Exterior speaker settings and tests (personal build). */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ExternalSpeakerCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences(ExternalSpeaker.PREFS, android.content.Context.MODE_PRIVATE) }
    var enabled by remember { mutableStateOf(prefs.getBoolean(ExternalSpeaker.KEY_ENABLED, false)) }
    var lockSounds by remember { mutableStateOf(prefs.getBoolean(ExternalSpeaker.KEY_LOCK_SOUNDS, true)) }
    var ped by remember { mutableStateOf(prefs.getBoolean(ExternalSpeaker.KEY_PED, true)) }
    var pedKmh by remember { mutableStateOf(prefs.getInt(ExternalSpeaker.KEY_PED_KMH, ExternalSpeaker.DEFAULT_PED_KMH)) }
    var pedSound by remember {
        mutableStateOf(prefs.getString(ExternalSpeaker.KEY_PED_SOUND, ExternalSpeaker.SOUND_HUM) ?: ExternalSpeaker.SOUND_HUM)
    }
    var megaOn by remember { mutableStateOf(false) }
    var outside by remember {
        mutableStateOf(prefs.getString(ExternalSpeaker.KEY_OUTPUT, ExternalSpeaker.OUTPUT_OUTSIDE) != ExternalSpeaker.OUTPUT_CABIN)
    }
    var gainDb by remember { mutableStateOf(prefs.getInt(ExternalSpeaker.KEY_GAIN_DB, 0)) }
    var pedGainDb by remember { mutableStateOf(prefs.getInt(ExternalSpeaker.KEY_PED_GAIN_DB, ExternalSpeaker.DEFAULT_PED_GAIN_DB)) }
    var pedOutside by remember {
        mutableStateOf(prefs.getString(ExternalSpeaker.KEY_PED_OUTPUT, ExternalSpeaker.OUTPUT_OUTSIDE) != ExternalSpeaker.OUTPUT_CABIN)
    }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val noHelper = stringResource(R.string.settings_extspk_no_service)

    fun run(block: suspend (ExternalSpeaker) -> String) {
        val spk = ExternalSpeaker.instance
        if (spk == null) {
            result = noHelper
            return
        }
        busy = true
        scope.launch {
            val text = withContext(Dispatchers.IO) { runCatching { block(spk) }.getOrElse { it.toString() } }
            busy = false
            result = text
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) run { it.playFile { context.contentResolver.openInputStream(uri) } }
    }
    var pendingKind by remember { mutableStateOf(ExternalSpeaker.KIND_LOCK) }
    var customVersion by remember { mutableStateOf(0) }
    val customPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val kind = pendingKind
            run { s -> s.setCustom(kind) { context.contentResolver.openInputStream(uri) }.also { customVersion++ } }
        }
    }

    var libraryFor by remember { mutableStateOf<String?>(null) }
    val libraryImport = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) run { s ->
            var n = 0
            uris.forEach { uri ->
                val name = context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (i >= 0 && c.moveToFirst()) c.getString(i) else null
                } ?: uri.lastPathSegment.orEmpty()
                n += s.importToLibrary(name) { context.contentResolver.openInputStream(uri) }
            }
            customVersion++
            "Imported $n sound(s). Library: ${s.libraryFiles().size} sounds."
        }
    }

    @Composable
    fun CustomSoundRow(kind: String, titleRes: Int) {
        val has = remember(customVersion) { ExternalSpeaker.instance?.hasCustom(kind) == true }
        val name = remember(customVersion) { ExternalSpeaker.instance?.customName(kind) }
        SettingActionRow(
            title = stringResource(titleRes),
            description = name ?: stringResource(if (has) R.string.settings_extspk_custom_mine else R.string.settings_extspk_custom_default),
            buttonLabel = stringResource(R.string.settings_extspk_custom_choose),
            onClick = { libraryFor = kind },
            secondButtonLabel = if (has) stringResource(R.string.settings_extspk_custom_reset) else null,
            onSecondClick = if (has) ({ run { s -> s.clearCustom(kind).also { customVersion++ } } }) else null,
        )
    }

    libraryFor?.let { kind ->
        val files = remember(customVersion) { ExternalSpeaker.instance?.libraryFiles().orEmpty() }
        AlertDialog(
            onDismissRequest = { libraryFor = null },
            confirmButton = { TextButton(onClick = { libraryFor = null }) { Text("OK") } },
            dismissButton = {
                TextButton(onClick = {
                    pendingKind = kind
                    libraryFor = null
                    customPicker.launch("audio/*")
                }) { Text(stringResource(R.string.settings_extspk_lib_other_file)) }
            },
            title = { Text(stringResource(R.string.settings_extspk_lib_title)) },
            text = {
                if (files.isEmpty()) Text(stringResource(R.string.settings_extspk_lib_empty), style = MaterialTheme.typography.bodySmall)
                // A lazy list: a library of a hundred sounds stays light.
                androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 420.dp)) {
                        items(files.size) { idx ->
                            val f = files[idx]
                            SettingActionRow(
                                title = f.nameWithoutExtension,
                                buttonLabel = stringResource(R.string.settings_extspk_lib_use),
                                onClick = {
                                    libraryFor = null
                                    run { s -> s.assignFromLibrary(kind, f).also { customVersion++ } }
                                },
                                secondButtonLabel = stringResource(R.string.settings_extspk_lib_play),
                                onSecondClick = { ExternalSpeaker.instance?.let { s -> scope.launch(Dispatchers.IO) { s.preview(f) } } },
                            )
                        }
                }
            },
        )
    }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_extspk_title),
                description = stringResource(R.string.settings_extspk_desc),
                checked = enabled,
                onCheckedChange = {
                    enabled = it
                    prefs.edit().putBoolean(ExternalSpeaker.KEY_ENABLED, it).apply()
                    if (!it) run { s -> s.stopAll() }
                },
            )
            if (enabled) {
                SettingDivider()
                SettingToggleRow(
                    title = stringResource(R.string.settings_extspk_lock_title),
                    description = stringResource(R.string.settings_extspk_lock_desc),
                    checked = lockSounds,
                    onCheckedChange = {
                        lockSounds = it
                        prefs.edit().putBoolean(ExternalSpeaker.KEY_LOCK_SOUNDS, it).apply()
                    },
                )
                val libCount = remember(customVersion) { ExternalSpeaker.instance?.libraryFiles()?.size ?: 0 }
                SettingActionRow(
                    title = stringResource(R.string.settings_extspk_lib_title),
                    description = stringResource(R.string.settings_extspk_lib_desc, libCount),
                    buttonLabel = stringResource(R.string.settings_extspk_lib_import),
                    onClick = { libraryImport.launch("*/*") },
                    secondButtonLabel = stringResource(R.string.settings_extspk_lib_from_transfer),
                    onSecondClick = { run { s -> s.importFromTransfer().also { customVersion++ } } },
                )
                if (libCount > 0) {
                    SettingActionRow(
                        title = "",
                        buttonLabel = stringResource(R.string.settings_extspk_lib_clear),
                        onClick = { run { s -> s.clearLibrary().also { customVersion++ } } },
                    )
                }
                if (lockSounds) {
                    CustomSoundRow(ExternalSpeaker.KIND_LOCK, R.string.settings_extspk_custom_lock)
                    CustomSoundRow(ExternalSpeaker.KIND_UNLOCK, R.string.settings_extspk_custom_unlock)
                }
                SettingDivider()
                SettingToggleRow(
                    title = stringResource(R.string.settings_extspk_ped_title),
                    description = stringResource(R.string.settings_extspk_ped_desc),
                    checked = ped,
                    onCheckedChange = {
                        ped = it
                        prefs.edit().putBoolean(ExternalSpeaker.KEY_PED, it).apply()
                    },
                )
                if (ped) {
                    SettingDivider()
                    SettingSliderRow(
                        title = stringResource(R.string.settings_extspk_ped_speed_title),
                        value = pedKmh.toFloat(),
                        onValueChange = { pedKmh = it.roundToInt() },
                        valueRange = 5f..30f,
                        valueLabel = "$pedKmh km/h",
                        steps = 30 - 5 - 1,
                        onValueChangeFinished = { prefs.edit().putInt(ExternalSpeaker.KEY_PED_KMH, pedKmh).apply() },
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    ) {
                        listOf(
                            ExternalSpeaker.SOUND_HUM to stringResource(R.string.settings_extspk_sound_hum),
                            ExternalSpeaker.SOUND_FILE to stringResource(R.string.settings_extspk_sound_mine),
                        ).forEach { (key, label) ->
                            FilterChip(
                                selected = pedSound == key,
                                onClick = {
                                    pedSound = key
                                    prefs.edit().putString(ExternalSpeaker.KEY_PED_SOUND, key).apply()
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                    if (pedSound == ExternalSpeaker.SOUND_FILE) {
                        CustomSoundRow(ExternalSpeaker.KIND_WARNING, R.string.settings_extspk_custom_warning)
                    }
                    SettingSliderRow(
                        title = stringResource(R.string.settings_extspk_ped_gain_title),
                        description = stringResource(R.string.settings_extspk_ped_gain_desc),
                        value = pedGainDb.toFloat(),
                        onValueChange = { pedGainDb = it.roundToInt() },
                        valueRange = -30f..0f,
                        valueLabel = "$pedGainDb dB",
                        steps = 30 - 1,
                        onValueChangeFinished = { prefs.edit().putInt(ExternalSpeaker.KEY_PED_GAIN_DB, pedGainDb).apply() },
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    ) {
                        listOf(
                            true to stringResource(R.string.settings_extspk_out_outside),
                            false to stringResource(R.string.settings_extspk_out_cabin),
                        ).forEach { (isOutside, label) ->
                            FilterChip(
                                selected = pedOutside == isOutside,
                                onClick = {
                                    pedOutside = isOutside
                                    prefs.edit().putString(
                                        ExternalSpeaker.KEY_PED_OUTPUT,
                                        if (isOutside) ExternalSpeaker.OUTPUT_OUTSIDE else ExternalSpeaker.OUTPUT_CABIN,
                                    ).apply()
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                }
                SettingDivider()
                SettingActionRow(
                    title = stringResource(R.string.settings_extspk_avas_title),
                    description = stringResource(R.string.settings_extspk_avas_desc),
                    buttonLabel = stringResource(R.string.settings_extspk_avas_switch_on),
                    onClick = { if (!busy) run { s -> s.avasSet(ExternalSpeaker.AVAS_SWITCH, 1) } },
                    secondButtonLabel = stringResource(R.string.settings_extspk_avas_read),
                    onSecondClick = { if (!busy) run { s -> s.avasRead() } },
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                ) {
                    (0..3).forEach { v ->
                        FilterChip(
                            selected = false,
                            onClick = { if (!busy) run { s -> s.avasSet(ExternalSpeaker.AVAS_SOURCE, v) } },
                            label = { Text(stringResource(R.string.settings_extspk_avas_sound, v)) },
                        )
                    }
                    FilterChip(
                        selected = false,
                        onClick = { if (!busy) run { s -> s.avasSet(ExternalSpeaker.AVAS_SWITCH, 0) } },
                        label = { Text(stringResource(R.string.settings_extspk_avas_switch_off)) },
                    )
                }
                SettingDivider()
                SettingSliderRow(
                    title = stringResource(R.string.settings_extspk_gain_title),
                    description = stringResource(R.string.settings_extspk_gain_desc),
                    value = gainDb.toFloat(),
                    onValueChange = { gainDb = it.roundToInt() },
                    valueRange = -30f..0f,
                    valueLabel = "$gainDb dB",
                    steps = 30 - 1,
                    onValueChangeFinished = { prefs.edit().putInt(ExternalSpeaker.KEY_GAIN_DB, gainDb).apply() },
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                ) {
                    listOf(
                        true to stringResource(R.string.settings_extspk_out_outside),
                        false to stringResource(R.string.settings_extspk_out_cabin),
                    ).forEach { (isOutside, label) ->
                        FilterChip(
                            selected = outside == isOutside,
                            onClick = {
                                outside = isOutside
                                prefs.edit().putString(
                                    ExternalSpeaker.KEY_OUTPUT,
                                    if (isOutside) ExternalSpeaker.OUTPUT_OUTSIDE else ExternalSpeaker.OUTPUT_CABIN,
                                ).apply()
                            },
                            label = { Text(label) },
                        )
                    }
                }
                SettingDivider()
                SettingActionRow(
                    title = stringResource(R.string.settings_extspk_test_title),
                    description = stringResource(R.string.settings_extspk_test_desc),
                    buttonLabel = stringResource(R.string.settings_extspk_test_ped),
                    onClick = {
                        if (!busy) run { s ->
                            s.testWarning()
                        }
                    },
                    secondButtonLabel = stringResource(R.string.settings_extspk_test_chime),
                    onSecondClick = { if (!busy) run { s -> s.testChime(locked = false) } },
                )
                SettingDivider()
                SettingActionRow(
                    title = stringResource(R.string.settings_extspk_play_title),
                    description = stringResource(R.string.settings_extspk_play_desc),
                    buttonLabel = stringResource(
                        if (megaOn) R.string.settings_extspk_mega_stop else R.string.settings_extspk_mega_start,
                    ),
                    onClick = {
                        val next = !megaOn
                        megaOn = next
                        run { s -> s.megaphone(next) }
                    },
                    secondButtonLabel = stringResource(R.string.settings_extspk_play_file),
                    onSecondClick = { runCatching { picker.launch("audio/*") } },
                )
                SettingDivider()
                SettingActionRow(
                    title = stringResource(R.string.settings_extspk_probe_title),
                    description = stringResource(R.string.settings_extspk_probe_desc),
                    buttonLabel = stringResource(R.string.settings_extspk_probe_button),
                    onClick = { if (!busy) run { s -> s.probe() } },
                    secondButtonLabel = stringResource(R.string.settings_extspk_stop),
                    onSecondClick = {
                        megaOn = false
                        run { s -> s.stopAll() }
                    },
                )
            }
        }
    }
    result?.let { text ->
        DiagnosticDialog(
            title = stringResource(R.string.settings_extspk_title),
            topic = "external-speaker",
            text = text,
            onDismiss = { result = null },
        )
    }
}

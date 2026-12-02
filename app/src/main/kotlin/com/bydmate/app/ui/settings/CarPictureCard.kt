package com.bydmate.app.ui.settings

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import com.bydmate.app.ui.dashboard.CarPicture
import com.bydmate.app.ui.theme.CardSurfaceElevated
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Dashboard car picture: the owner's own photo instead of the stock one (personal build). */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun CarPictureCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preset by remember { mutableStateOf(CarPicture.preset(context)) }
    val done = stringResource(R.string.settings_car_picture_done)
    val failed = stringResource(R.string.settings_car_picture_failed)

    fun finish(ok: Boolean) {
        preset = CarPicture.preset(context)
        Toast.makeText(context, if (ok) done else failed, Toast.LENGTH_LONG).show()
    }

    fun choose(p: String) {
        CarPicture.setPreset(context, p)
        preset = p
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                CarPicture.import(context) { context.contentResolver.openInputStream(uri) }
            }
            finish(ok)
        }
    }

    val names = mapOf(
        CarPicture.PRESET_DEFAULT to stringResource(R.string.settings_car_picture_default),
        "sealion06" to "Sea Lion 06",
        "songplus" to "Song Plus",
        "songl" to "Song L",
    )

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingActionRow(
                title = stringResource(R.string.settings_car_picture_title),
                description = stringResource(R.string.settings_car_picture_desc),
                buttonLabel = stringResource(R.string.settings_car_picture_choose),
                onClick = {
                    // Head units without a file picker: fall back to car.jpg / car.png in Download.
                    val launched = try {
                        picker.launch("image/*")
                        true
                    } catch (_: ActivityNotFoundException) {
                        false
                    }
                    if (!launched) {
                        scope.launch {
                            finish(withContext(Dispatchers.IO) { CarPicture.importFromDownloads(context) })
                        }
                    }
                },
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            ) {
                val options = names.keys.toMutableList()
                if (CarPicture.hasCustom(context)) options += CarPicture.PRESET_CUSTOM
                options.forEach { p ->
                    FilterChip(
                        selected = preset == p,
                        onClick = { choose(p) },
                        label = {
                            Text(names[p] ?: stringResource(R.string.settings_car_picture_custom))
                        },
                    )
                }
            }
        }
    }
}

/** Personal build: shows what the Google Maps screen reader sees, for HUD troubleshooting. */
@Composable
internal fun GoogleMapsHudCheckCard() {
    var text by remember { mutableStateOf<String?>(null) }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingActionRow(
                title = stringResource(R.string.settings_gmaps_check_title),
                description = stringResource(R.string.settings_gmaps_check_desc),
                buttonLabel = stringResource(R.string.settings_gmaps_check_button),
                onClick = { text = com.bydmate.app.navdata.GoogleMapsA11yFeed.status() },
            )
        }
    }
    text?.let { status ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { text = null },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { text = null }) {
                    Text("OK")
                }
            },
            title = { Text(stringResource(R.string.settings_gmaps_check_title)) },
            text = {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    Text(status, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                }
            },
        )
    }
}

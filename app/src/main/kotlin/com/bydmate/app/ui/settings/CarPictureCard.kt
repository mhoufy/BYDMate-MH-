package com.bydmate.app.ui.settings

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
@Composable
internal fun CarPictureCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var custom by remember { mutableStateOf(CarPicture.hasCustom(context)) }
    val done = stringResource(R.string.settings_car_picture_done)
    val failed = stringResource(R.string.settings_car_picture_failed)

    fun finish(ok: Boolean) {
        custom = CarPicture.hasCustom(context)
        Toast.makeText(context, if (ok) done else failed, Toast.LENGTH_LONG).show()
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
                secondButtonLabel = if (custom) stringResource(R.string.settings_car_picture_default) else null,
                onSecondClick = if (custom) {
                    {
                        CarPicture.reset(context)
                        custom = false
                    }
                } else {
                    null
                },
            )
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
                    androidx.compose.material3.Text("OK")
                }
            },
            title = { androidx.compose.material3.Text(stringResource(R.string.settings_gmaps_check_title)) },
            text = {
                Box(Modifier.verticalScroll(rememberScrollState())) {
                    androidx.compose.material3.Text(status, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                }
            },
        )
    }
}

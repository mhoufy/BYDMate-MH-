package com.bydmate.app.parked

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.data.telegram.ReportField
import com.bydmate.app.data.telegram.TelegramReporter
import com.bydmate.app.service.TrackingService
import com.bydmate.app.transfer.PhoneTransfer
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * Parked check-ins (personal build, experiment): an alarm every [INTERVAL_MS] asks Android to wake
 * the head unit while the car is off. If the car only sleeps the head unit (instead of cutting its
 * power), the alarm fires: BYDMate notes it, waits briefly for Wi-Fi and sends a short Telegram
 * report with the last known car state. Every wake is logged to Download/BYDMate-Transfer, so one
 * night shows whether the car allows it at all (gaps = the head unit was powered down).
 */
object ParkedCheckIn {
    private const val TAG = "ParkedCheckIn"
    const val PREFS = "parked_checkin"
    const val KEY_ENABLED = "enabled"
    const val INTERVAL_MS = 15 * 60_000L
    private const val REQUEST = 7311

    fun enabled(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        if (on) schedule(context) else cancel(context)
        log(context, if (on) "check-ins switched on" else "check-ins switched off")
    }

    private fun intent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, REQUEST, Intent(context, ParkedCheckInReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Next wake in [INTERVAL_MS], allowed while the device idles (Android may stretch it a little). */
    fun schedule(context: Context) {
        if (!enabled(context)) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + INTERVAL_MS, intent(context))
    }

    private fun cancel(context: Context) {
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(intent(context))
    }

    fun logFile(context: Context) = File(PhoneTransfer.folder(context), "parked-checkins.txt")

    fun log(context: Context, line: String) {
        runCatching {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val f = logFile(context)
            if (f.length() > 200_000) f.writeText("")
            f.appendText("$ts  $line\n")
        }
        Log.i(TAG, line)
    }

    fun recent(context: Context, lines: Int = 40): String =
        runCatching { logFile(context).readLines().takeLast(lines).joinToString("\n") }.getOrDefault("").ifEmpty { "No check-ins logged yet." }

    fun wifiUp(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)
}

@AndroidEntryPoint
class ParkedCheckInReceiver : BroadcastReceiver() {
    @Inject lateinit var reporter: TelegramReporter

    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        if (!ParkedCheckIn.enabled(app)) return
        ParkedCheckIn.schedule(app) // next one first, whatever happens below
        val data = TrackingService.lastData.value
        val carOn = data?.powerState == 2
        if (carOn) {
            ParkedCheckIn.log(app, "woke (car on: no report)")
            return
        }
        val pending = goAsync()
        val wl = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BYDMate:parked-checkin")
        wl.acquire(90_000L)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val net = withTimeoutOrNull(45_000L) {
                    while (!ParkedCheckIn.wifiUp(app)) delay(2_000L)
                    true
                } ?: false
                val text = "Parked check-in: head unit woke at " +
                    SimpleDateFormat("HH:mm", Locale.US).format(Date()) +
                    ". Values are the last known ones."
                val result = if (net) {
                    runCatching {
                        reporter.sendRuleReport(
                            "Parked check-in",
                            setOf(ReportField.SOC, ReportField.RANGE, ReportField.OPENINGS, ReportField.LOCATION),
                            text,
                        ).toString()
                    }.getOrElse { "send failed: ${it.message}" }
                } else {
                    "no internet within 45 s"
                }
                ParkedCheckIn.log(app, "woke; network: $net; telegram: $result")
            } finally {
                runCatching { if (wl.isHeld) wl.release() }
                pending.finish()
            }
        }
    }
}

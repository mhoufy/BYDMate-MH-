package com.bydmate.app.diagnostics

import android.content.Context
import android.os.Build
import android.util.Base64
import com.bydmate.app.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Personal build: sends a diagnostic text straight to the owner's GitHub repository, as a file
 * under diagnostics/ on the "diagnostics" branch (that branch builds nothing). Needs a GitHub
 * access token the owner pastes once in Settings, limited to this one repository.
 */
object GitHubDiagnostics {
    private const val PREFS = "github_diagnostics"
    private const val KEY_TOKEN = "token"
    private const val KEY_REPO = "repo"
    const val DEFAULT_REPO = "mhoufy/BYDMate-MH-"
    private const val BRANCH = "diagnostics"

    fun token(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, "") ?: ""

    fun repo(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_REPO, DEFAULT_REPO) ?: DEFAULT_REPO

    fun save(context: Context, token: String, repo: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TOKEN, token.trim())
            .putString(KEY_REPO, repo.trim().ifEmpty { DEFAULT_REPO })
            .apply()
    }

    /** Uploads [text] as diagnostics/<time>-<topic>.txt; returns a one-line result for the screen. Blocking. */
    fun upload(context: Context, topic: String, text: String): String {
        val token = token(context)
        if (token.isBlank()) return "No GitHub token saved. Add it under Settings → Display → GitHub diagnostics."
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val safeTopic = topic.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "-").trim('-')
        val path = "diagnostics/$stamp-$safeTopic.txt"
        val header = buildString {
            appendLine("BYDMate ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android ${Build.VERSION.RELEASE} SDK ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Time: $stamp")
            appendLine("Topic: $topic")
            appendLine()
        }
        val content = header + text
        // A copy always stays on the car (Download/BYDMate-Transfer), reachable from the phone page.
        val local = runCatching {
            java.io.File(com.bydmate.app.transfer.PhoneTransfer.folder(context), "diag-$stamp-$safeTopic.txt")
                .apply { writeText(content) }.name
        }.getOrNull()
        val code = runCatching { put(context, token, path, content) }.getOrElse { e ->
            runCatching { java.io.File(pendingDir(context), "$stamp-$safeTopic.txt").writeText(content) }
            return "Could not reach GitHub (${e.message}). Saved on the car${local?.let { " as $it" } ?: ""}; " +
                "it will be sent with the next successful send."
        }
        val pending = if (code in 200..201) flushPending(context, token) else 0
        return when (code) {
            200, 201 -> "Sent to GitHub: $path" + if (pending > 0) " (+$pending saved earlier)" else ""
            401 -> "GitHub refused the token (401). Check that it was pasted completely."
            403, 404 -> "GitHub refused access ($code). The token needs Contents: read and write on ${repo(context)}."
            else -> "GitHub answered $code."
        }
    }

    private fun pendingDir(context: Context) = java.io.File(context.filesDir, "diag_pending").apply { mkdirs() }

    /** A crash report: kept on the car and sent with the next successful "Send to GitHub". */
    fun queueCrash(context: Context, throwable: Throwable) {
        runCatching {
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.US).format(java.util.Date())
            val text = "BYDMate ${com.bydmate.app.BuildConfig.VERSION_NAME} crash, $stamp\n" +
                "thread: ${Thread.currentThread().name}\n\n${throwable.stackTraceToString()}"
            java.io.File(pendingDir(context), "$stamp-crash.txt").writeText(text)
            runCatching {
                java.io.File(com.bydmate.app.transfer.PhoneTransfer.folder(context), "crash-$stamp.txt").writeText(text)
            }
        }
    }

    private fun flushPending(context: Context, token: String): Int {
        var sent = 0
        pendingDir(context).listFiles()?.sortedBy { it.name }?.forEach { f ->
            val ok = runCatching { put(context, token, "diagnostics/${f.name}", f.readText()) in 200..201 }.getOrDefault(false)
            if (ok) { f.delete(); sent++ }
        }
        return sent
    }

    private fun put(context: Context, token: String, path: String, content: String): Int {
        val body = JSONObject()
            .put("message", "Diagnostics: ${path.substringAfter('/')}")
            .put("branch", BRANCH)
            .put("content", Base64.encodeToString(content.toByteArray(), Base64.NO_WRAP))
        val conn = URL("https://api.github.com/repos/${repo(context)}/contents/$path").openConnection() as HttpURLConnection
        conn.requestMethod = "PUT"
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = conn.responseCode
        conn.disconnect()
        return code
    }
}

package com.bydmate.app.transfer

import android.content.Context
import android.os.Environment
import android.util.Log
import com.bydmate.app.diagnostics.GitHubDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Timer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.schedule

/**
 * Phone transfer (personal build): a small web page served by BYDMate on the car's Wi-Fi.
 * A phone on the same network opens it to send text (e.g. the GitHub diagnostics token)
 * or files to the car, and to download files from the car's transfer folder.
 * Every address carries a random code, and the page stops by itself after [SESSION_MS].
 */
object PhoneTransfer {

    data class State(
        val running: Boolean = false,
        val url: String? = null,
        val lastText: String? = null,
        val received: List<String> = emptyList(),
        val message: String? = null,
    )

    private const val TAG = "PhoneTransfer"
    private const val PREFERRED_PORT = 8080
    private const val SESSION_MS = 30 * 60_000L
    private const val MAX_TEXT = 64 * 1024
    private const val MAX_HEAD = 16 * 1024
    private const val MAX_CONNECTIONS = 8
    private const val READ_TIMEOUT_MS = 30_000

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var server: ServerSocket? = null
    @Volatile private var code: String = ""
    @Volatile private var timer: Timer? = null
    private val open = AtomicInteger(0)
    private lateinit var appContext: Context

    fun folder(context: Context): File {
        val pub = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "BYDMate-Transfer")
        if ((pub.isDirectory || pub.mkdirs()) && pub.canWrite()) return pub
        return File(context.getExternalFilesDir(null), "transfer").apply { mkdirs() }
    }

    @Synchronized
    fun start(context: Context, lanAddress: String?): State {
        if (_state.value.running) return _state.value
        appContext = context.applicationContext
        if (lanAddress == null) {
            _state.value = State(message = "no_network")
            return _state.value
        }
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), PREFERRED_PORT))
        } catch (_: IOException) {
            ss.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0))
        }
        server = ss
        code = newCode()
        val url = "http://$lanAddress:${ss.localPort}/t/$code/"
        _state.value = State(running = true, url = url, received = listFiles().map { it.name })
        Thread({ acceptLoop(ss) }, "PhoneTransferAccept").apply { isDaemon = true; start() }
        timer = Timer("PhoneTransferTimer", true).apply { schedule(SESSION_MS) { stop() } }
        Log.i(TAG, "started on port ${ss.localPort}")
        return _state.value
    }

    @Synchronized
    fun stop() {
        timer?.cancel(); timer = null
        try { server?.close() } catch (_: IOException) {}
        server = null
        _state.value = _state.value.copy(running = false, url = null)
    }

    fun clearText() { _state.value = _state.value.copy(lastText = null) }

    fun listFiles(): List<File> =
        if (!::appContext.isInitialized) emptyList()
        else folder(appContext).listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }.orEmpty()

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (_: IOException) { break }
            if (open.incrementAndGet() > MAX_CONNECTIONS) {
                open.decrementAndGet(); try { s.close() } catch (_: IOException) {}
                continue
            }
            Thread({
                try { handle(s) } catch (e: Exception) { Log.w(TAG, "request failed: ${e.message}") } finally {
                    open.decrementAndGet(); try { s.close() } catch (_: IOException) {}
                }
            }, "PhoneTransferConn").apply { isDaemon = true; start() }
        }
    }

    private class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>)

    private fun readHead(input: InputStream): Request? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (buf.size() > MAX_HEAD) return null
        }
        val lines = buf.toString("ISO-8859-1").split("\r\n")
        val parts = lines.first().split(" ")
        if (parts.size < 2) return null
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "").split('&').filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        val headers = lines.drop(1).filter { it.contains(':') }.associate {
            it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim()
        }
        return Request(parts[0], path, query, headers)
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = READ_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val out = socket.getOutputStream()
        val req = readHead(input) ?: return
        val prefix = "/t/$code"
        if (code.isEmpty() || !(req.path == prefix || req.path.startsWith("$prefix/"))) {
            respond(out, 404, "text/plain", "Not found".toByteArray()); return
        }
        val sub = req.path.removePrefix(prefix).ifEmpty { "/" }
        val length = req.headers["content-length"]?.toLongOrNull()
        when {
            req.method == "GET" && sub == "/" -> respond(out, 200, "text/html; charset=utf-8", page().toByteArray())
            req.method == "GET" && sub.startsWith("/f/") -> sendFile(out, URLDecoder.decode(sub.removePrefix("/f/"), "UTF-8"))
            req.method == "POST" && sub == "/text" -> {
                if (length == null || length > MAX_TEXT) { respond(out, 413, "text/plain", "Text too long".toByteArray()); return }
                val text = String(readExact(input, length.toInt()), Charsets.UTF_8).trim()
                respond(out, 200, "text/plain; charset=utf-8", receiveText(text, req.query["github"] == "1").toByteArray())
            }
            req.method == "POST" && sub == "/upload" -> {
                if (length == null) { respond(out, 411, "text/plain", "Length required".toByteArray()); return }
                val name = req.query["name"].orEmpty()
                val saved = saveUpload(input, name, length)
                respond(out, 200, "text/plain; charset=utf-8", "Saved on the car: $saved".toByteArray())
            }
            else -> respond(out, 404, "text/plain", "Not found".toByteArray())
        }
    }

    private fun receiveText(text: String, asGitHubToken: Boolean): String {
        if (text.isEmpty()) return "Nothing to send"
        return if (asGitHubToken) {
            GitHubDiagnostics.save(appContext, text, GitHubDiagnostics.repo(appContext))
            _state.value = _state.value.copy(message = "github_saved")
            "GitHub diagnostics token saved in BYDMate"
        } else {
            _state.value = _state.value.copy(lastText = text, message = "text")
            "Text received. It is shown on the car screen, with a Copy button"
        }
    }

    private fun readExact(input: InputStream, n: Int): ByteArray {
        val data = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(data, off, n - off)
            if (r < 0) throw IOException("closed early")
            off += r
        }
        return data
    }

    private fun safeName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^\\p{L}\\p{N}._ ()\\-]"), "_").trim().trimStart('.')
        return base.ifEmpty { "file" }.take(120)
    }

    private fun saveUpload(input: InputStream, rawName: String, length: Long): String {
        val dir = folder(appContext)
        val name = safeName(rawName)
        var target = File(dir, name)
        var i = 1
        while (target.exists()) {
            target = File(dir, name.substringBeforeLast('.') + " ($i)" + name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" })
            i++
        }
        val part = File(dir, target.name + ".part")
        FileOutputStream(part).use { fo ->
            val buf = ByteArray(64 * 1024)
            var left = length
            while (left > 0) {
                val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (r < 0) { part.delete(); throw IOException("closed early") }
                fo.write(buf, 0, r)
                left -= r
            }
        }
        part.renameTo(target)
        _state.value = _state.value.copy(received = listFiles().map { it.name }, message = "file")
        Log.i(TAG, "received ${target.name} ($length bytes)")
        return target.name
    }

    private fun sendFile(out: OutputStream, name: String) {
        val f = File(folder(appContext), safeName(name))
        if (!f.isFile) { respond(out, 404, "text/plain", "Not found".toByteArray()); return }
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${f.length()}\r\n" +
            "Content-Disposition: attachment; filename=\"${f.name.replace("\"", "")}\"\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        f.inputStream().use { it.copyTo(out, 64 * 1024) }
        out.flush()
    }

    private fun respond(out: OutputStream, status: Int, type: String, body: ByteArray) {
        val reason = when (status) { 200 -> "OK"; 404 -> "Not Found"; 411 -> "Length Required"; 413 -> "Payload Too Large"; else -> "Error" }
        out.write("HTTP/1.1 $status $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(body)
        out.flush()
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun page(): String {
        val files = listFiles().joinToString("") {
            val link = "f/" + URLEncoder.encode(it.name, "UTF-8").replace("+", "%20")
            "<li><a href=\"$link\">${esc(it.name)}</a> <small>${it.length() / 1024} KB</small></li>"
        }.ifEmpty { "<li><small>No files yet</small></li>" }
        return """<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>BYDMate transfer</title><style>
body{font-family:-apple-system,system-ui,sans-serif;margin:0;padding:16px;background:#111;color:#eee;max-width:640px}
h1{font-size:22px}h2{font-size:17px;margin-top:28px}textarea{width:100%;box-sizing:border-box;min-height:110px;font-size:16px;border-radius:10px;padding:10px;background:#222;color:#eee;border:1px solid #444}
button{font-size:17px;padding:12px 18px;border-radius:10px;border:0;background:#2f7cf6;color:#fff;margin:8px 8px 0 0}
button.alt{background:#3a3a3a}#msg{margin-top:12px;padding:10px;border-radius:10px;background:#1d3b1d;display:none}
a{color:#7fb0ff}li{margin:6px 0}input[type=file]{font-size:16px;margin-top:6px}progress{width:100%}</style></head><body>
<h1>BYDMate &larr; phone</h1>
<h2>Send text</h2>
<textarea id="t" placeholder="Paste text, a link or a token"></textarea>
<button onclick="sendText(false)">Send to car</button><button class="alt" onclick="sendText(true)">Save as GitHub token</button>
<h2>Send files</h2>
<input type="file" id="f" multiple><br><button onclick="sendFiles()">Upload</button>
<progress id="p" value="0" max="1" style="display:none"></progress>
<div id="msg"></div>
<h2>Files on the car</h2><ul>$files</ul>
<script>
function show(m){var e=document.getElementById('msg');e.textContent=m;e.style.display='block'}
function sendText(gh){var t=document.getElementById('t').value;if(!t.trim()){show('Nothing to send');return}
fetch('text'+(gh?'?github=1':''),{method:'POST',headers:{'Content-Type':'text/plain;charset=utf-8'},body:t}).then(r=>r.text()).then(show).catch(e=>show('Failed: '+e))}
function sendFiles(){var fs=document.getElementById('f').files;if(!fs.length){show('Choose a file first');return}
var p=document.getElementById('p');p.style.display='block';var i=0;
function next(){if(i>=fs.length){show('Done: '+fs.length+' file(s) sent');setTimeout(()=>location.reload(),1500);return}
var f=fs[i];var x=new XMLHttpRequest();x.open('POST','upload?name='+encodeURIComponent(f.name));
x.upload.onprogress=function(e){if(e.lengthComputable){p.value=e.loaded/e.total}};
x.onload=function(){show(x.responseText);i++;next()};x.onerror=function(){show('Failed: '+f.name)};x.send(f)}
next()}
</script></body></html>"""
    }

    private fun newCode(): String {
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val rnd = SecureRandom()
        return (1..8).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
    }
}

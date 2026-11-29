package app.tvfiles.net

import app.tvfiles.ops.Transfers
import app.tvfiles.util.formatDate
import app.tvfiles.util.formatSize
import app.tvfiles.util.localIPv4s
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileInputStream
import java.net.URLEncoder

/**
 * A small web server so a phone or PC browser can browse, download and upload files to the TV.
 */
object WebShare {
    val running = MutableStateFlow<String?>(null)
    var port: Int = 8080
        private set
    private var server: Server? = null

    fun start(root: File, port: Int) {
        stop()
        val s = Server(root, port)
        s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        server = s
        this.port = port
        running.value = root.absolutePath
    }

    fun stop() {
        server?.stop()
        server = null
        running.value = null
    }

    fun urls(): List<String> = localIPv4s().map { "http://$it:$port/" }

    private class Server(root: File, port: Int) : NanoHTTPD(port) {
        private val root: File = root.canonicalFile

        override fun serve(session: IHTTPSession): Response = try {
            handle(session)
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error: ${e.message}")
        }

        private fun handle(s: IHTTPSession): Response {
            val uri = s.uri ?: "/"
            val f = File(root, uri).canonicalFile
            if (f != root && !f.path.startsWith(root.path + File.separator)) {
                return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden")
            }
            if (s.method == Method.POST && f.isDirectory) {
                val files = HashMap<String, String>()
                s.parseBody(files)
                val params = s.parameters
                params["mkdir"]?.firstOrNull()?.let(::clean)?.takeIf { it.isNotEmpty() }?.let { File(f, it).mkdirs() }
                val names = params["file"] ?: emptyList()
                for ((key, tmp) in files) {
                    if (!key.startsWith("file")) continue
                    val idx = if (key == "file") 0 else key.removePrefix("file").toIntOrNull()?.minus(1) ?: continue
                    val name = clean(names.getOrNull(idx) ?: "upload")
                    if (name.isEmpty()) continue
                    val dest = unique(f, name)
                    File(tmp).inputStream().use { i -> dest.outputStream().use { o -> i.copyTo(o, 256 * 1024) } }
                }
                Transfers.changed.update { it + 1 }
                return newFixedLengthResponse(Response.Status.REDIRECT_SEE_OTHER, MIME_HTML, "")
                    .apply { addHeader("Location", encodePath(uri)) }
            }
            return when {
                f.isDirectory -> newFixedLengthResponse(Response.Status.OK, MIME_HTML, listing(uri, f))
                f.isFile -> serveFile(s, f)
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
            }
        }

        private fun serveFile(s: IHTTPSession, f: File): Response {
            val mime = getMimeTypeForFile(f.name) ?: "application/octet-stream"
            val len = f.length()
            val range = s.headers["range"]
            if (range != null && range.startsWith("bytes=") && len > 0) {
                val spec = range.removePrefix("bytes=").substringBefore(',')
                val a = spec.substringBefore('-').trim()
                val b = spec.substringAfter('-', "").trim()
                val start: Long
                val end: Long
                if (a.isEmpty()) {
                    start = (len - (b.toLongOrNull() ?: 0L)).coerceAtLeast(0L); end = len - 1
                } else {
                    start = a.toLongOrNull() ?: 0L
                    end = (b.toLongOrNull() ?: (len - 1)).coerceAtMost(len - 1)
                }
                if (start >= len || start > end) {
                    return newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "")
                        .apply { addHeader("Content-Range", "bytes */$len") }
                }
                val ins = FileInputStream(f).also { it.channel.position(start) }
                return newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, ins, end - start + 1).apply {
                    addHeader("Content-Range", "bytes $start-$end/$len")
                    addHeader("Accept-Ranges", "bytes")
                }
            }
            return newFixedLengthResponse(Response.Status.OK, mime, FileInputStream(f), len).apply {
                addHeader("Accept-Ranges", "bytes")
                if (s.parameters.containsKey("dl")) {
                    addHeader("Content-Disposition", "attachment; filename*=UTF-8''" + enc(f.name))
                }
            }
        }

        private fun clean(name: String) = name.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001f]"), "").trim().takeIf { it != "." && it != ".." } ?: ""

        private fun unique(dir: File, name: String): File {
            var f = File(dir, name)
            var i = 1
            val base = name.substringBeforeLast('.', name)
            val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
            while (f.exists()) f = File(dir, "$base (${i++})$ext")
            return f
        }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        private fun encodePath(p: String) = p.split('/').joinToString("/") { enc(it) }.ifEmpty { "/" }
        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        private fun listing(uri: String, dir: File): String {
            val base = if (uri.endsWith("/")) uri else "$uri/"
            val items = (dir.listFiles() ?: emptyArray())
                .filter { !it.isHidden }
                .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            val rows = buildString {
                if (base != "/") {
                    val parent = base.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }
                    append("<tr><td><a href=\"${encodePath(parent)}\">&#11014; Parent folder</a></td><td></td><td></td><td></td></tr>")
                }
                for (f in items) {
                    val href = encodePath(base + f.name) + if (f.isDirectory) "/" else ""
                    val icon = if (f.isDirectory) "&#128193;" else "&#128196;"
                    append("<tr><td><a href=\"$href\">$icon ${esc(f.name)}</a></td>")
                    append("<td>${if (f.isDirectory) "" else formatSize(f.length())}</td>")
                    append("<td>${formatDate(f.lastModified())}</td>")
                    append("<td>${if (f.isDirectory) "" else "<a href=\"$href?dl=1\">Download</a>"}</td></tr>")
                }
            }
            return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>TV File Manager - ${esc(uri)}</title><style>
body{font-family:system-ui,sans-serif;background:#0f1115;color:#e6e8ee;margin:0;padding:16px;max-width:1000px;margin:auto}
a{color:#7ab8ff;text-decoration:none}table{width:100%;border-collapse:collapse}td{padding:8px;border-bottom:1px solid #232731;word-break:break-all}
td:nth-child(2),td:nth-child(3),td:nth-child(4){white-space:nowrap;color:#a7aebd;font-size:.9em}
.box{background:#181b21;border-radius:12px;padding:12px;margin:12px 0}input,button{font-size:1em;margin:4px}
button{background:#7ab8ff;color:#00213f;border:0;border-radius:8px;padding:8px 14px}
</style></head><body><h2>&#128250; ${esc(uri)}</h2>
<div class="box"><form method="post" enctype="multipart/form-data"><b>Upload to this folder:</b><br>
<input type="file" name="file" multiple> <button type="submit">Upload</button></form>
<form method="post" enctype="multipart/form-data"><input name="mkdir" placeholder="New folder name"> <button type="submit">Create folder</button></form></div>
<table>$rows</table></body></html>"""
        }
    }
}

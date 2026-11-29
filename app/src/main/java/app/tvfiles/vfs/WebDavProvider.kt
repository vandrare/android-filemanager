package app.tvfiles.vfs

import android.util.Xml
import app.tvfiles.data.Connection
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import org.xmlpull.v1.XmlPullParser
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URLDecoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

object TrustAll {
    val manager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    fun apply(b: OkHttpClient.Builder) {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(manager), SecureRandom())
        b.sslSocketFactory(ctx.socketFactory, manager)
        b.hostnameVerifier { _, _ -> true }
    }
}

/** WebDAV (Nextcloud, ownCloud, Synology, Apache/nginx DAV, ...) over HTTP(S) with Basic auth. */
class WebDavProvider(
    private val conn: Connection,
    password: String?,
    secure: Boolean,
) : FileProvider {
    override val recursiveDelete = true
    private val scheme = if (secure) "https" else "http"
    private val auth: String? =
        if (!conn.anonymous && conn.username.isNotBlank()) Credentials.basic(conn.username, password ?: "", Charsets.UTF_8) else null
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .apply { if (secure && conn.trustAllCerts) TrustAll.apply(this) }
        .build()

    private fun url(path: String, dir: Boolean = false): HttpUrl {
        val b = HttpUrl.Builder().scheme(scheme).host(conn.host).port(conn.effectivePort)
        val segs = path.split('/').filter { it.isNotEmpty() }
        segs.forEach { b.addPathSegment(it) }
        if (dir && segs.isNotEmpty()) b.addPathSegment("")
        return b.build()
    }

    private fun req(url: HttpUrl) = Request.Builder().url(url).apply { auth?.let { header("Authorization", it) } }

    private fun exec(r: Request): Response {
        val resp = client.newCall(r).execute()
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            throw IOException(
                when (code) {
                    401 -> "Authentication failed (401)"
                    403 -> "Access denied (403)"
                    404 -> "Not found (404)"
                    405 -> "Not allowed (405)"
                    409 -> "Conflict (409) - parent folder missing?"
                    412 -> "Already exists (412)"
                    507 -> "Server storage full (507)"
                    else -> "Server error (HTTP $code)"
                }
            )
        }
        return resp
    }

    override fun rootPath(): String = PathUtil.normalize(conn.path.ifBlank { "/" })

    private fun propfind(path: String, depth: String): List<VFile> {
        val body = PROPFIND.toRequestBody("application/xml; charset=utf-8".toMediaType())
        val r = req(url(path, depth == "1")).method("PROPFIND", body).header("Depth", depth).build()
        exec(r).use { resp -> return parse(resp.body!!.byteStream()) }
    }

    override fun list(path: String): List<VFile> {
        val self = PathUtil.normalize(path)
        return propfind(path, "1").filter { PathUtil.normalize(it.path) != self }
    }

    override fun stat(path: String): VFile =
        propfind(path, "0").firstOrNull() ?: throw FileNotFoundException(path)

    override fun mkdir(path: String) {
        exec(req(url(path, true)).method("MKCOL", null).build()).close()
    }

    override fun delete(path: String, isDir: Boolean) {
        exec(req(url(path, isDir)).delete().build()).close()
    }

    override fun rename(from: String, to: String) {
        val isDir = runCatching { stat(from).isDir }.getOrDefault(false)
        exec(
            req(url(from, isDir)).method("MOVE", null)
                .header("Destination", url(to, isDir).toString())
                .header("Overwrite", "F").build()
        ).close()
    }

    override fun openRead(path: String, offset: Long): InputStream {
        val b = req(url(path)).get()
        if (offset > 0) b.header("Range", "bytes=$offset-")
        val resp = exec(b.build())
        val ins = resp.body!!.byteStream()
        if (offset > 0 && resp.code == 200) {
            var left = offset
            while (left > 0) {
                val s = ins.skip(left)
                if (s <= 0) break
                left -= s
            }
        }
        return ins
    }

    override fun openWrite(path: String): OutputStream {
        val pipeIn = PipedInputStream(512 * 1024)
        val pipeOut = PipedOutputStream(pipeIn)
        val body = object : RequestBody() {
            override fun contentType(): MediaType = "application/octet-stream".toMediaType()
            override fun writeTo(sink: BufferedSink) {
                pipeIn.source().use { sink.writeAll(it) }
            }
        }
        val future = uploader.submit<Unit> {
            try {
                exec(req(url(path)).put(body).build()).close()
            } finally {
                runCatching { pipeIn.close() }
            }
        }
        return object : FilterOutputStream(pipeOut) {
            override fun write(b: ByteArray, off: Int, len: Int) = pipeOut.write(b, off, len)
            override fun close() {
                super.close()
                try {
                    future.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw (e.cause as? IOException) ?: IOException(e.cause?.message ?: "Upload failed")
                }
            }
        }
    }

    private fun hrefToPath(href: String): String {
        val raw = if (href.startsWith("http://") || href.startsWith("https://")) {
            href.toHttpUrlOrNull()?.encodedPath ?: href
        } else href
        val decoded = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
        return PathUtil.normalize(decoded)
    }

    private fun parse(ins: InputStream): List<VFile> {
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        p.setInput(ins, null)
        val out = ArrayList<VFile>()
        var href: String? = null
        var isDir = false
        var len = 0L
        var mod = 0L
        val text = StringBuilder()
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    text.setLength(0)
                    when (p.name) {
                        "response" -> { href = null; isDir = false; len = 0L; mod = 0L }
                        "collection" -> isDir = true
                    }
                }
                XmlPullParser.TEXT -> text.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "href" -> href = text.toString().trim()
                    "getcontentlength" -> len = text.toString().trim().toLongOrNull() ?: 0L
                    "getlastmodified" -> mod = parseDate(text.toString().trim())
                    "response" -> href?.let { h ->
                        val path = hrefToPath(h)
                        out += VFile(PathUtil.name(path), path, isDir, len, mod)
                    }
                }
            }
            ev = p.next()
        }
        return out
    }

    private fun parseDate(s: String): Long =
        runCatching { SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(s)?.time ?: 0L }
            .getOrDefault(0L)

    companion object {
        private val uploader = Executors.newCachedThreadPool()
        private const val PROPFIND = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""
    }
}

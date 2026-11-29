package app.tvfiles.util

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.tvfiles.data.AppSettings
import app.tvfiles.data.SortBy
import app.tvfiles.vfs.NeedPasswordException
import app.tvfiles.vfs.PathUtil
import app.tvfiles.vfs.VFile
import java.io.File
import java.io.FileNotFoundException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun formatSize(b: Long): String {
    if (b < 1024) return "$b B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = b / 1024.0
    var i = 0
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    return String.format(Locale.US, if (v < 10) "%.1f %s" else "%.0f %s", v, units[i])
}

private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
fun formatDate(t: Long): String = if (t <= 0) "" else synchronized(dateFmt) { dateFmt.format(Date(t)) }

fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()

fun friendlyError(e: Throwable): String {
    var c: Throwable? = e
    while (c != null) {
        when (c) {
            is NeedPasswordException -> return "Password required"
            is UnknownHostException -> return "Server not found: ${c.message}"
            is ConnectException -> return "Can't connect - is the server on and reachable?"
            is SocketTimeoutException -> return "Connection timed out"
            is FileNotFoundException -> return "Not found: ${c.message}"
        }
        val m = c.message.orEmpty()
        if (m.contains("LOGON_FAILURE", true) || m.contains("Auth fail", true)) return "Wrong user name or password"
        if (m.contains("ACCESS_DENIED", true)) return "Access denied"
        if (m.contains("BAD_NETWORK_NAME", true)) return "Share not found"
        c = c.cause
    }
    return e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
}

enum class Kind { DIR, VIDEO, AUDIO, IMAGE, TEXT, ARCHIVE, APK, PDF, SUBTITLE, OTHER }

object FileTypes {
    private val video = setOf("mp4", "mkv", "avi", "mov", "m4v", "webm", "ts", "m2ts", "mts", "wmv", "flv", "mpg", "mpeg", "3gp", "vob", "ogv", "divx", "rmvb")
    private val audio = setOf("mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav", "wma", "aiff", "aif", "ape", "mka", "alac", "amr", "mid", "midi")
    private val image = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
    private val text = setOf("txt", "md", "log", "json", "xml", "csv", "ini", "conf", "cfg", "yml", "yaml", "toml", "sh", "py", "js", "ts", "kt", "java", "c", "h", "cpp", "hpp", "html", "htm", "css", "nfo", "properties", "m3u", "m3u8", "pls", "cue", "gradle", "sql", "bat", "ps1", "env", "rc", "service")
    private val subtitle = setOf("srt", "vtt", "ass", "ssa", "sub")
    private val extraMime = mapOf(
        "mkv" to "video/x-matroska", "ts" to "video/mp2t", "m2ts" to "video/mp2t", "flac" to "audio/flac",
        "opus" to "audio/ogg", "srt" to "application/x-subrip", "apk" to "application/vnd.android.package-archive",
        "heic" to "image/heic", "webp" to "image/webp", "md" to "text/markdown",
    )

    fun kind(f: VFile): Kind = if (f.isDir) Kind.DIR else kind(f.name)

    fun kind(name: String): Kind {
        val e = PathUtil.ext(name)
        return when {
            e in video -> Kind.VIDEO
            e in audio -> Kind.AUDIO
            e in image -> Kind.IMAGE
            e in subtitle -> Kind.SUBTITLE
            e in text -> Kind.TEXT
            e == "zip" -> Kind.ARCHIVE
            e == "apk" -> Kind.APK
            e == "pdf" -> Kind.PDF
            else -> Kind.OTHER
        }
    }

    fun mime(name: String): String {
        val e = PathUtil.ext(name)
        return extraMime[e] ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(e) ?: "*/*"
    }
}

/** Natural ordering: "Episode 2" sorts before "Episode 10". */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ie = i; while (ie < a.length && a[ie].isDigit()) ie++
                var je = j; while (je < b.length && b[je].isDigit()) je++
                val na = a.substring(i, ie).trimStart('0')
                val nb = b.substring(j, je).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
                i = ie; j = je
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}

fun sortFiles(list: List<VFile>, s: AppSettings): List<VFile> {
    val filtered = if (s.showHidden) list else list.filter { !it.hidden }
    val byName = Comparator<VFile> { x, y -> NaturalOrder.compare(x.name, y.name) }
    var cmp: Comparator<VFile> = when (s.sortBy) {
        SortBy.NAME -> byName
        SortBy.SIZE -> compareBy<VFile> { it.size }.then(byName)
        SortBy.DATE -> compareBy<VFile> { it.modified }.then(byName)
        SortBy.TYPE -> compareBy<VFile> { PathUtil.ext(it.name) }.then(byName)
    }
    if (s.sortDesc) cmp = cmp.reversed()
    return if (s.foldersFirst) filtered.sortedWith(compareByDescending<VFile> { it.isDir }.then(cmp))
    else filtered.sortedWith(cmp)
}

fun localIPv4s(): List<String> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .mapNotNull { it.hostAddress }
}.getOrDefault(emptyList())

data class StorageRoot(val name: String, val path: String, val removable: Boolean, val free: Long, val total: Long)

object StorageRoots {
    private fun root(name: String, dir: File, removable: Boolean): StorageRoot {
        val (free, total) = runCatching { StatFs(dir.path).let { it.availableBytes to it.totalBytes } }.getOrDefault(0L to 0L)
        return StorageRoot(name, dir.absolutePath, removable, free, total)
    }

    fun list(ctx: Context): List<StorageRoot> {
        val out = LinkedHashMap<String, StorageRoot>()
        val sm = ctx.getSystemService(StorageManager::class.java)
        runCatching {
            for (v in sm.storageVolumes) {
                val state = v.state
                if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                val dir: File = if (Build.VERSION.SDK_INT >= 30) v.directory ?: continue
                else runCatching { File(v.javaClass.getMethod("getPath").invoke(v) as String) }.getOrNull() ?: continue
                val name = if (v.isPrimary) "Internal storage" else v.getDescription(ctx)
                out[dir.absolutePath] = root(name, dir, v.isRemovable)
            }
        }
        // Some TVs mount USB drives under /storage without reporting them as volumes.
        File("/storage").listFiles()?.forEach { d ->
            if (d.isDirectory && d.name != "emulated" && d.name != "self" && d.canRead() && d.absolutePath !in out) {
                out[d.absolutePath] = root("USB ${d.name}", d, true)
            }
        }
        if (out.isEmpty()) {
            val d = Environment.getExternalStorageDirectory()
            out[d.absolutePath] = root("Internal storage", d, false)
        }
        out["/"] = StorageRoot("System root (/)", "/", false, 0, 0)
        return out.values.toList()
    }

    fun quickAccess(): List<Pair<String, String>> = listOf(
        "Downloads" to Environment.DIRECTORY_DOWNLOADS,
        "Movies" to Environment.DIRECTORY_MOVIES,
        "Music" to Environment.DIRECTORY_MUSIC,
        "Pictures" to Environment.DIRECTORY_PICTURES,
        "Camera (DCIM)" to Environment.DIRECTORY_DCIM,
        "Documents" to Environment.DIRECTORY_DOCUMENTS,
    ).map { (label, type) -> label to File(Environment.getExternalStorageDirectory(), type).absolutePath }
}

object Perms {
    fun hasStorage(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Returns false when the device has no screen for granting the permission (common on Android TV). */
    fun request(act: Activity): Boolean {
        if (Build.VERSION.SDK_INT >= 30) {
            val intents = listOf(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${act.packageName}")),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
            )
            for (i in intents) {
                try { act.startActivity(i); return true } catch (_: Exception) {}
            }
            return false
        }
        ActivityCompat.requestPermissions(
            act, arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1
        )
        return true
    }
}

object Opener {
    private fun uri(ctx: Context, f: File): Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)

    fun openWith(ctx: Context, f: File, mime: String) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri(ctx, f), mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(Intent.createChooser(i, "Open ${f.name} with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            toast(ctx, "No app installed can open this file type")
        }
    }

    fun installApk(ctx: Context, f: File) {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                toast(ctx, "Allow installing apps for TV File Manager, then try again")
            } catch (e: Exception) {
                toast(ctx, "Enable 'Unknown sources' for TV File Manager in Settings > Security")
            }
            return
        }
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri(ctx, f), "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try { ctx.startActivity(i) } catch (e: Exception) { toast(ctx, "Can't start the package installer") }
    }
}

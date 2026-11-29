package app.tvfiles.vfs

import app.tvfiles.App
import app.tvfiles.data.Connection
import app.tvfiles.data.Connections
import app.tvfiles.data.Proto
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

data class VFile(
    val name: String,
    /** Absolute, '/'-separated path inside its provider. Directories have no trailing slash (except "/"). */
    val path: String,
    val isDir: Boolean,
    val size: Long = 0L,
    val modified: Long = 0L,
    val hidden: Boolean = name.startsWith("."),
)

/**
 * A file system: local storage or a network server. All calls block and must run off the main thread.
 */
interface FileProvider : Closeable {
    /** True if [delete] removes non-empty directories by itself. */
    val recursiveDelete: Boolean get() = false
    fun rootPath(): String
    fun list(path: String): List<VFile>
    fun stat(path: String): VFile
    fun mkdir(path: String)
    fun delete(path: String, isDir: Boolean)
    fun rename(from: String, to: String)
    fun openRead(path: String, offset: Long = 0L): InputStream
    fun openWrite(path: String): OutputStream
    fun exists(path: String): Boolean = try {
        stat(path); true
    } catch (e: Exception) {
        false
    }

    override fun close() {}
}

class NeedPasswordException(val conn: Connection) : Exception("Password required for ${conn.name}")

object PathUtil {
    fun normalize(path: String): String {
        val segs = path.split('/').filter { it.isNotEmpty() && it != "." }
        return "/" + segs.joinToString("/")
    }

    fun join(dir: String, name: String): String =
        if (dir.endsWith("/")) dir + name else "$dir/$name"

    fun parent(path: String): String {
        val p = path.trimEnd('/')
        val i = p.lastIndexOf('/')
        return if (i <= 0) "/" else p.substring(0, i)
    }

    fun name(path: String): String = path.trimEnd('/').substringAfterLast('/')

    fun ext(name: String): String =
        if (!name.contains('.') || name.lastIndexOf('.') == 0) "" else name.substringAfterLast('.').lowercase()

    fun baseName(name: String): String =
        if (!name.contains('.') || name.lastIndexOf('.') == 0) name else name.substringBeforeLast('.')
}

/** Registry of live file providers, keyed by connection id ("local" for this device). */
object Vfs {
    const val LOCAL = "local"
    val local = LocalProvider()
    private val providers = ConcurrentHashMap<String, FileProvider>()
    private val sessionPasswords = ConcurrentHashMap<String, String>()

    fun get(connId: String): FileProvider {
        if (connId == LOCAL) return local
        providers[connId]?.let { return it }
        synchronized(this) {
            providers[connId]?.let { return it }
            val conn = Connections.get(connId) ?: throw IOException("This connection no longer exists")
            val pw = sessionPasswords[connId] ?: conn.password()
            if (pw == null && !conn.anonymous && conn.keyPath.isBlank()) throw NeedPasswordException(conn)
            val p = create(conn, pw)
            providers[connId] = p
            return p
        }
    }

    fun create(conn: Connection, password: String?): FileProvider = when (conn.proto) {
        Proto.SMB -> SmbProvider(conn, password)
        Proto.FTP -> FtpProvider(conn, password, secure = false)
        Proto.FTPS -> FtpProvider(conn, password, secure = true)
        Proto.SFTP -> SftpProvider(conn, password, File(App.instance.filesDir, "known_hosts"))
        Proto.WEBDAV -> WebDavProvider(conn, password, secure = false)
        Proto.WEBDAVS -> WebDavProvider(conn, password, secure = true)
    }

    fun setSessionPassword(connId: String, password: String) {
        sessionPasswords[connId] = password
        invalidate(connId)
    }

    fun invalidate(connId: String) {
        providers.remove(connId)?.let { p -> Thread { runCatching { p.close() } }.start() }
    }

    fun label(connId: String): String =
        if (connId == LOCAL) "This device" else Connections.get(connId)?.name ?: "Network"
}

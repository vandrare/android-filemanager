package app.tvfiles.vfs

import app.tvfiles.data.Connection
import jcifs.CIFSContext
import jcifs.SmbConstants
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.util.Properties

/** SMB 1/2/3 (Windows shares, Samba, most NAS boxes) via jcifs-ng. Paths are "/share/dir/file". */
class SmbProvider(private val conn: Connection, password: String?) : FileProvider {
    override val recursiveDelete = true

    private val base = "smb://" + conn.host +
        (if (conn.port > 0 && conn.port != 445) ":${conn.port}" else "") + "/"

    private val ctx: CIFSContext

    init {
        val props = Properties().apply {
            setProperty("jcifs.smb.client.minVersion", "SMB1")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            setProperty("jcifs.smb.client.responseTimeout", "30000")
            setProperty("jcifs.smb.client.soTimeout", "35000")
            setProperty("jcifs.smb.client.connTimeout", "10000")
            setProperty("jcifs.resolveOrder", "DNS,BCAST")
            setProperty("jcifs.smb.client.ipcSigningEnforced", "false")
        }
        val baseCtx = BaseContext(PropertyConfiguration(props))
        ctx = if (conn.anonymous || conn.username.isBlank()) {
            baseCtx.withGuestCrendentials()
        } else {
            baseCtx.withCredentials(
                NtlmPasswordAuthenticator(conn.domain.ifBlank { null }, conn.username, password ?: "")
            )
        }
    }

    private fun res(path: String, dir: Boolean): SmbFile {
        val segs = path.split('/').filter { it.isNotEmpty() }
        var f = SmbFile(base, ctx)
        for ((i, s) in segs.withIndex()) {
            f = SmbFile(f, if (i < segs.lastIndex || dir) "$s/" else s)
        }
        return f
    }

    override fun rootPath(): String = PathUtil.normalize(conn.path.ifBlank { "/" })

    override fun list(path: String): List<VFile> {
        val isRoot = PathUtil.normalize(path) == "/"
        val dir = res(path, true)
        return dir.listFiles().mapNotNull { f ->
            val n = f.name.trimEnd('/')
            if (isRoot) {
                if (f.type != SmbConstants.TYPE_SHARE || n.equals("IPC$", ignoreCase = true)) return@mapNotNull null
                return@mapNotNull VFile(n, PathUtil.join(path, n), true, hidden = n.endsWith("$"))
            }
            val isDir = f.isDirectory
            VFile(
                name = n,
                path = PathUtil.join(path, n),
                isDir = isDir,
                size = if (isDir) 0L else f.length(),
                modified = f.lastModified(),
                hidden = n.startsWith(".") || f.isHidden,
            )
        }
    }

    override fun stat(path: String): VFile {
        val p = PathUtil.normalize(path)
        if (p == "/") return VFile("", "/", true)
        val f = res(p, false)
        if (!f.exists()) throw FileNotFoundException(p)
        val isDir = f.isDirectory
        return VFile(PathUtil.name(p), p, isDir, if (isDir) 0L else f.length(), f.lastModified())
    }

    override fun mkdir(path: String) = res(path, true).mkdir()

    override fun delete(path: String, isDir: Boolean) = res(path, isDir).delete()

    override fun rename(from: String, to: String) {
        val probe = res(from, false)
        val isDir = probe.isDirectory
        res(from, isDir).renameTo(res(to, isDir))
    }

    override fun openRead(path: String, offset: Long): InputStream {
        val ins = res(path, false).openInputStream()
        if (offset > 0) {
            var left = offset
            while (left > 0) {
                val s = ins.skip(left)
                if (s <= 0) break
                left -= s
            }
        }
        return ins
    }

    override fun openWrite(path: String): OutputStream = res(path, false).openOutputStream()

    override fun close() {
        runCatching { ctx.close() }
    }
}

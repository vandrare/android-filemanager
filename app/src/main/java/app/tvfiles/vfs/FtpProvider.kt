package app.tvfiles.vfs

import app.tvfiles.data.Connection
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPConnectionClosedException
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.util.TrustManagerUtils
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException

/** FTP and explicit/implicit FTPS via Apache Commons Net. Each open stream gets its own connection. */
class FtpProvider(
    private val conn: Connection,
    private val password: String?,
    private val secure: Boolean,
) : FileProvider {
    private val lock = Any()
    private var shared: FTPClient? = null
    private var hasMlsd: Boolean? = null

    private fun connect(): FTPClient {
        val port = conn.effectivePort
        val c: FTPClient = if (secure) {
            FTPSClient("TLS", port == 990).also {
                if (conn.trustAllCerts) it.setTrustManager(TrustManagerUtils.getAcceptAllTrustManager())
            }
        } else FTPClient()
        c.setAutodetectUTF8(true)
        c.setControlEncoding("UTF-8")
        c.setConnectTimeout(15_000)
        c.setDefaultTimeout(30_000)
        c.connect(conn.host, port)
        if (!FTPReply.isPositiveCompletion(c.replyCode)) {
            runCatching { c.disconnect() }
            throw IOException("FTP server refused the connection")
        }
        c.setSoTimeout(60_000)
        if (c is FTPSClient) {
            c.execPBSZ(0)
            c.execPROT("P")
        }
        val anon = conn.anonymous || conn.username.isBlank()
        val ok = c.login(if (anon) "anonymous" else conn.username, if (anon) "guest@" else password ?: "")
        if (!ok) {
            val reply = c.replyString?.trim().orEmpty()
            runCatching { c.disconnect() }
            throw IOException("Login failed. $reply")
        }
        c.enterLocalPassiveMode()
        c.setFileType(FTP.BINARY_FILE_TYPE)
        c.setBufferSize(256 * 1024)
        return c
    }

    private fun <T> withClient(block: (FTPClient) -> T): T = synchronized(lock) {
        var c = shared
        if (c == null || !c.isConnected) {
            c = connect(); shared = c
        }
        try {
            block(c)
        } catch (e: IOException) {
            if (e is FTPConnectionClosedException || e is SocketException || !c.isConnected) {
                runCatching { c.disconnect() }
                val fresh = connect()
                shared = fresh
                block(fresh)
            } else throw e
        }
    }

    private fun reply(c: FTPClient) = c.replyString?.trim().orEmpty()

    override fun rootPath(): String {
        if (conn.path.isNotBlank()) return PathUtil.normalize(conn.path)
        return withClient { it.printWorkingDirectory() } ?: "/"
    }

    private fun toVFile(dir: String, f: FTPFile) = VFile(
        name = f.name,
        path = PathUtil.join(dir, f.name),
        isDir = f.isDirectory || f.isSymbolicLink,
        size = if (f.isDirectory) 0L else f.size.coerceAtLeast(0L),
        modified = f.timestamp?.timeInMillis ?: 0L,
    )

    override fun list(path: String): List<VFile> = withClient { c ->
        if (!c.changeWorkingDirectory(path)) throw IOException("Can't open folder: ${reply(c)}")
        val mlsd = hasMlsd ?: runCatching { c.hasFeature("MLSD") || c.hasFeature("MLST") }.getOrDefault(false).also { hasMlsd = it }
        val files: Array<FTPFile> = if (mlsd) c.mlistDir() else c.listFiles()
        files.filter { it.name != "." && it.name != ".." && it.name.isNotEmpty() }.map { toVFile(path, it) }
    }

    override fun stat(path: String): VFile {
        val p = PathUtil.normalize(path)
        if (p == "/") return VFile("", "/", true)
        val name = PathUtil.name(p)
        return list(PathUtil.parent(p)).find { it.name == name } ?: throw FileNotFoundException(p)
    }

    override fun mkdir(path: String) = withClient { c ->
        if (!c.makeDirectory(path)) throw IOException("Can't create folder: ${reply(c)}")
    }

    override fun delete(path: String, isDir: Boolean) = withClient { c ->
        val ok = if (isDir) c.removeDirectory(path) else c.deleteFile(path)
        if (!ok) throw IOException("Delete failed: ${reply(c)}")
    }

    override fun rename(from: String, to: String) = withClient { c ->
        if (!c.rename(from, to)) throw IOException("Rename failed: ${reply(c)}")
    }

    override fun openRead(path: String, offset: Long): InputStream {
        val c = connect()
        if (offset > 0) c.setRestartOffset(offset)
        val ins = c.retrieveFileStream(path) ?: run {
            val r = reply(c)
            runCatching { c.disconnect() }
            throw IOException("Can't read file: $r")
        }
        return object : FilterInputStream(ins) {
            override fun close() {
                try {
                    super.close()
                } finally {
                    runCatching { c.disconnect() }
                }
            }
        }
    }

    override fun openWrite(path: String): OutputStream {
        val c = connect()
        val os: OutputStream = c.storeFileStream(path) ?: run {
            val r = reply(c)
            runCatching { c.disconnect() }
            throw IOException("Can't write file: $r")
        }
        return object : FilterOutputStream(os) {
            override fun write(b: ByteArray, off: Int, len: Int) = os.write(b, off, len)
            override fun close() {
                try {
                    super.close()
                    if (!c.completePendingCommand()) throw IOException("Upload failed: ${reply(c)}")
                } finally {
                    runCatching { c.logout() }
                    runCatching { c.disconnect() }
                }
            }
        }
    }

    override fun close() = synchronized(lock) {
        shared?.let { runCatching { it.logout() }; runCatching { it.disconnect() } }
        shared = null
    }
}

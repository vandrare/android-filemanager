package app.tvfiles.vfs

import app.tvfiles.data.Connection
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** SFTP over SSH via JSch. Supports password, keyboard-interactive and private-key login. */
class SftpProvider(
    private val conn: Connection,
    private val password: String?,
    private val knownHosts: File,
) : FileProvider {
    private val lock = Any()
    private var session: Session? = null
    private var channel: ChannelSftp? = null

    private class Creds(val pw: String?) : UserInfo, UIKeyboardInteractive {
        override fun getPassphrase(): String? = pw
        override fun getPassword(): String? = pw
        override fun promptPassword(message: String?) = pw != null
        override fun promptPassphrase(message: String?) = pw != null
        override fun promptYesNo(message: String?) = true
        override fun showMessage(message: String?) {}
        override fun promptKeyboardInteractive(
            destination: String?, name: String?, instruction: String?,
            prompt: Array<String>?, echo: BooleanArray?,
        ): Array<String>? = if (pw == null) null else Array(prompt?.size ?: 0) { pw }
    }

    private fun session(): Session = synchronized(lock) {
        session?.let { if (it.isConnected) return it }
        val jsch = JSch()
        runCatching {
            if (!knownHosts.exists()) knownHosts.createNewFile()
            jsch.setKnownHosts(knownHosts.absolutePath)
        }
        if (conn.keyPath.isNotBlank()) {
            jsch.addIdentity(conn.keyPath, password?.takeIf { it.isNotEmpty() }?.toByteArray())
        }
        val s = jsch.getSession(conn.username.ifBlank { "root" }, conn.host, conn.effectivePort)
        if (!password.isNullOrEmpty()) s.setPassword(password)
        s.userInfo = Creds(password)
        s.setConfig("StrictHostKeyChecking", "no")
        s.setConfig("PreferredAuthentications", "publickey,keyboard-interactive,password")
        s.serverAliveInterval = 30_000
        s.connect(15_000)
        session = s
        s
    }

    private fun newChannel(): ChannelSftp =
        (session().openChannel("sftp") as ChannelSftp).also { it.connect(15_000) }

    private fun <T> sftp(block: (ChannelSftp) -> T): T = synchronized(lock) {
        fun ch(): ChannelSftp {
            val c = channel
            if (c != null && c.isConnected && !c.isClosed) return c
            return newChannel().also { channel = it }
        }
        try {
            try {
                block(ch())
            } catch (e: JSchException) {
                // Session dropped: reconnect once.
                runCatching { session?.disconnect() }
                session = null; channel = null
                block(ch())
            }
        } catch (e: SftpException) {
            throw IOException(e.message ?: "SFTP error ${e.id}", e)
        } catch (e: JSchException) {
            throw IOException(e.message ?: "SSH error", e)
        }
    }

    override fun rootPath(): String =
        if (conn.path.isNotBlank()) PathUtil.normalize(conn.path) else sftp { it.home }

    private fun attrsToVFile(name: String, path: String, a: SftpATTRS) =
        VFile(name, path, a.isDir, if (a.isDir) 0L else a.size, a.mTime * 1000L)

    override fun list(path: String): List<VFile> = sftp { ch ->
        val out = ArrayList<VFile>()
        val entries = ch.ls(path)
        for (e in entries) {
            val entry = e as ChannelSftp.LsEntry
            val n = entry.filename
            if (n == "." || n == "..") continue
            val p = PathUtil.join(path, n)
            var a = entry.attrs
            if (a.isLink) runCatching { a = ch.stat(p) }
            out += attrsToVFile(n, p, a)
        }
        out
    }

    override fun stat(path: String): VFile = sftp { ch ->
        attrsToVFile(PathUtil.name(path), path, ch.stat(path))
    }

    override fun mkdir(path: String) = sftp { it.mkdir(path) }

    override fun delete(path: String, isDir: Boolean) = sftp { if (isDir) it.rmdir(path) else it.rm(path) }

    override fun rename(from: String, to: String) = sftp { it.rename(from, to) }

    override fun openRead(path: String, offset: Long): InputStream {
        val ch = try { newChannel() } catch (e: JSchException) { throw IOException(e.message, e) }
        val ins = try {
            ch.get(path, null, offset)
        } catch (e: SftpException) {
            ch.disconnect(); throw IOException(e.message ?: "Can't read file", e)
        }
        return object : FilterInputStream(ins) {
            override fun close() {
                try { super.close() } finally { ch.disconnect() }
            }
        }
    }

    override fun openWrite(path: String): OutputStream {
        val ch = try { newChannel() } catch (e: JSchException) { throw IOException(e.message, e) }
        val os: OutputStream = try {
            ch.put(path, null as SftpProgressMonitor?, ChannelSftp.OVERWRITE)
        } catch (e: SftpException) {
            ch.disconnect(); throw IOException(e.message ?: "Can't write file", e)
        }
        return object : FilterOutputStream(os) {
            override fun write(b: ByteArray, off: Int, len: Int) = os.write(b, off, len)
            override fun close() {
                try { super.close() } finally { ch.disconnect() }
            }
        }
    }

    override fun close() = synchronized(lock) {
        runCatching { channel?.disconnect() }
        runCatching { session?.disconnect() }
        channel = null; session = null
    }
}

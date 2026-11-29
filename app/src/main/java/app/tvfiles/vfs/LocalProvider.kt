package app.tvfiles.vfs

import android.os.Environment
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class LocalProvider : FileProvider {
    override val recursiveDelete = true

    override fun rootPath(): String = Environment.getExternalStorageDirectory().absolutePath

    private fun File.toVFile() = VFile(
        name = name.ifEmpty { "/" },
        path = absolutePath,
        isDir = isDirectory,
        size = if (isFile) length() else 0L,
        modified = lastModified(),
        hidden = isHidden,
    )

    override fun list(path: String): List<VFile> {
        val dir = File(path)
        val arr = dir.listFiles() ?: throw IOException(
            if (!dir.exists()) "Folder not found" else "Can't read this folder (permission denied)"
        )
        return arr.map { it.toVFile() }
    }

    override fun stat(path: String): VFile {
        val f = File(path)
        if (!f.exists()) throw FileNotFoundException(path)
        return f.toVFile()
    }

    override fun mkdir(path: String) {
        val f = File(path)
        if (!f.mkdirs() && !f.isDirectory) throw IOException("Can't create folder ${f.name}")
    }

    override fun delete(path: String, isDir: Boolean) {
        val f = File(path)
        val ok = if (f.isDirectory) f.deleteRecursively() else f.delete()
        if (!ok && f.exists()) throw IOException("Can't delete ${f.name}")
    }

    override fun rename(from: String, to: String) {
        val dst = File(to)
        if (dst.exists() && File(from).canonicalPath != dst.canonicalPath) throw IOException("${dst.name} already exists")
        if (!File(from).renameTo(dst)) throw IOException("Rename failed")
    }

    override fun openRead(path: String, offset: Long): InputStream =
        FileInputStream(path).also { if (offset > 0) it.channel.position(offset) }

    override fun openWrite(path: String): OutputStream {
        File(path).parentFile?.mkdirs()
        return FileOutputStream(path)
    }
}

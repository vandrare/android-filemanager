package app.tvfiles.ops

import android.content.Context
import app.tvfiles.data.Conflict
import app.tvfiles.data.Prefs
import app.tvfiles.vfs.FileProvider
import app.tvfiles.vfs.PathUtil
import app.tvfiles.vfs.VFile
import app.tvfiles.vfs.Vfs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

enum class TaskStatus { RUNNING, DONE, FAILED, CANCELLED }

data class TaskProgress(
    val status: TaskStatus = TaskStatus.RUNNING,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val current: String = "",
    val error: String? = null,
)

class TransferTask(val id: Long, val title: String) {
    val progress = MutableStateFlow(TaskProgress())
    @Volatile internal var job: Job? = null
    val isActive: Boolean get() = progress.value.status == TaskStatus.RUNNING
    fun cancel() { job?.cancel() }
    internal fun addBytes(n: Long) = progress.update { it.copy(bytesDone = it.bytesDone + n) }
}

/** Background file operations (copy / move / delete / zip / unzip) between any two file systems. */
object Transfers {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ids = AtomicLong()
    private const val BUF = 256 * 1024

    val tasks = MutableStateFlow<List<TransferTask>>(emptyList())

    /** Incremented whenever an operation finishes, so open folders can refresh. */
    val changed = MutableStateFlow(0)

    private fun start(title: String, body: suspend (TransferTask) -> Unit): TransferTask {
        val t = TransferTask(ids.incrementAndGet(), title)
        tasks.update { it + t }
        t.job = scope.launch {
            try {
                body(t)
                t.progress.update { it.copy(status = TaskStatus.DONE, current = "") }
            } catch (e: CancellationException) {
                t.progress.update { it.copy(status = TaskStatus.CANCELLED, current = "") }
            } catch (e: Throwable) {
                t.progress.update {
                    it.copy(status = TaskStatus.FAILED, current = "", error = e.message ?: e.javaClass.simpleName)
                }
            } finally {
                changed.update { it + 1 }
            }
        }
        return t
    }

    fun clearFinished() = tasks.update { l -> l.filter { it.isActive } }

    private fun describe(files: List<VFile>) = if (files.size == 1) files[0].name else "${files.size} items"

    private class Entry(val file: VFile, val rel: String)

    private suspend fun walk(p: FileProvider, f: VFile, rel: String, out: MutableList<Entry>) {
        currentCoroutineContext().ensureActive()
        out += Entry(f, rel)
        if (f.isDir) for (c in p.list(f.path)) walk(p, c, "$rel/${c.name}", out)
    }

    private suspend fun pump(ins: InputStream, out: OutputStream, t: TransferTask) {
        val buf = ByteArray(BUF)
        val ctx = currentCoroutineContext()
        while (true) {
            ctx.ensureActive()
            val n = ins.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            t.addBytes(n.toLong())
        }
    }

    fun uniqueName(p: FileProvider, dir: String, name: String): String {
        val base = PathUtil.baseName(name)
        val ext = PathUtil.ext(name).let { if (it.isEmpty()) "" else ".${name.substringAfterLast('.')}" }
        for (i in 1..9999) {
            val candidate = PathUtil.join(dir, "$base ($i)$ext")
            if (!p.exists(candidate)) return candidate
        }
        throw IOException("No free file name for $name")
    }

    /** Where [name] should land in [dir], or null to skip it. */
    private fun resolveTarget(p: FileProvider, dir: String, name: String, policy: Conflict, srcPath: String?): String? {
        val first = PathUtil.join(dir, name)
        if (first == srcPath) return uniqueName(p, dir, name)
        if (!p.exists(first)) return first
        return when (policy) {
            Conflict.OVERWRITE -> first
            Conflict.SKIP -> null
            Conflict.RENAME -> uniqueName(p, dir, name)
        }
    }

    private suspend fun copyOne(sp: FileProvider, src: VFile, dp: FileProvider, dst: String, t: TransferTask) {
        t.progress.update { it.copy(current = src.name) }
        try {
            sp.openRead(src.path).use { ins -> dp.openWrite(dst).use { out -> pump(ins, out, t) } }
        } catch (e: Throwable) {
            runCatching { dp.delete(dst, false) }
            throw e
        }
        t.progress.update { it.copy(filesDone = it.filesDone + 1) }
    }

    private suspend fun deleteTree(p: FileProvider, f: VFile) {
        currentCoroutineContext().ensureActive()
        if (f.isDir && !p.recursiveDelete) for (c in p.list(f.path)) deleteTree(p, c)
        p.delete(f.path, f.isDir)
    }

    fun copy(srcConn: String, files: List<VFile>, dstConn: String, dstDir: String, move: Boolean): TransferTask =
        start("${if (move) "Move" else "Copy"} ${describe(files)} → ${Vfs.label(dstConn)}: $dstDir") { t ->
            val sp = Vfs.get(srcConn)
            val dp = Vfs.get(dstConn)
            val policy = Prefs.current.conflict
            val same = srcConn == dstConn
            val dst = dstDir.trimEnd('/').ifEmpty { "/" }
            if (same) for (f in files) {
                if (f.isDir && (dst == f.path || dst.startsWith(f.path.trimEnd('/') + "/"))) {
                    throw IOException("Can't put a folder inside itself")
                }
            }
            var pending = files
            if (move && same) {
                val rest = ArrayList<VFile>()
                for (f in files) {
                    if (PathUtil.parent(f.path) == dst) continue
                    val target = resolveTarget(dp, dst, f.name, policy, f.path) ?: continue
                    try {
                        sp.rename(f.path, target)
                    } catch (e: Exception) {
                        rest += f
                    }
                }
                pending = rest
            }
            if (pending.isEmpty()) return@start
            t.progress.update { it.copy(current = "Scanning…") }
            val plan = ArrayList<Pair<Entry, String>>()
            for (f in pending) {
                val top = resolveTarget(dp, dst, f.name, policy, if (same) f.path else null) ?: continue
                val entries = ArrayList<Entry>()
                walk(sp, f, "", entries)
                entries.forEach { plan += it to (top + it.rel) }
            }
            t.progress.update {
                it.copy(
                    bytesTotal = plan.sumOf { p -> if (p.first.file.isDir) 0L else p.first.file.size },
                    filesTotal = plan.count { p -> !p.first.file.isDir },
                    current = "",
                )
            }
            for ((e, target) in plan) {
                currentCoroutineContext().ensureActive()
                if (e.file.isDir) {
                    try { dp.mkdir(target) } catch (ex: Exception) { if (!dp.exists(target)) throw ex }
                } else copyOne(sp, e.file, dp, target, t)
            }
            if (move) for (f in pending) deleteTree(sp, f)
        }

    fun delete(connId: String, files: List<VFile>): TransferTask = start("Delete ${describe(files)}") { t ->
        val p = Vfs.get(connId)
        t.progress.update { it.copy(filesTotal = files.size) }
        for (f in files) {
            t.progress.update { it.copy(current = f.name) }
            deleteTree(p, f)
            t.progress.update { it.copy(filesDone = it.filesDone + 1) }
        }
    }

    private class Counting(ins: InputStream, val onCount: (Long) -> Unit) : FilterInputStream(ins) {
        private var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) onCount(++count) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) { count += it; onCount(count) } }
    }

    /** Extracts a .zip. If [intoFolder] is true, a folder named after the archive is created first. */
    fun extract(connId: String, zip: VFile, dstDir: String, intoFolder: Boolean): TransferTask =
        start("Extract ${zip.name}") { t ->
            val p = Vfs.get(connId)
            var dir = dstDir
            if (intoFolder) {
                dir = PathUtil.join(dstDir, PathUtil.baseName(zip.name))
                if (p.exists(dir)) dir = uniqueName(p, dstDir, PathUtil.baseName(zip.name))
                p.mkdir(dir)
            }
            t.progress.update { it.copy(bytesTotal = zip.size) }
            val made = HashSet<String>()
            val raw = Counting(p.openRead(zip.path)) { n -> t.progress.update { it.copy(bytesDone = n) } }
            ZipInputStream(BufferedInputStream(raw, 64 * 1024)).use { z ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val e = z.nextEntry ?: break
                    val segs = e.name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
                    if (segs.isEmpty() || segs.any { it == ".." }) continue
                    val dirs = if (e.isDirectory) segs else segs.dropLast(1)
                    var cur = dir
                    for (s in dirs) {
                        cur = PathUtil.join(cur, s)
                        if (made.add(cur)) runCatching { p.mkdir(cur) }
                    }
                    if (!e.isDirectory) {
                        t.progress.update { it.copy(current = segs.last()) }
                        val target = segs.fold(dir) { acc, s -> PathUtil.join(acc, s) }
                        p.openWrite(target).use { out ->
                            val buf = ByteArray(BUF)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = z.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        t.progress.update { it.copy(filesDone = it.filesDone + 1) }
                    }
                }
            }
        }

    fun compress(connId: String, files: List<VFile>, dstDir: String, zipName: String): TransferTask =
        start("Compress → $zipName") { t ->
            val p = Vfs.get(connId)
            val entries = ArrayList<Pair<Entry, String>>()
            for (f in files) {
                val list = ArrayList<Entry>()
                walk(p, f, "", list)
                list.forEach { entries += it to (f.name + it.rel) }
            }
            t.progress.update {
                it.copy(
                    bytesTotal = entries.sumOf { e -> if (e.first.file.isDir) 0L else e.first.file.size },
                    filesTotal = entries.count { e -> !e.first.file.isDir },
                )
            }
            val target = resolveTarget(p, dstDir, zipName, Conflict.RENAME, null)!!
            try {
                ZipOutputStream(BufferedOutputStream(p.openWrite(target), 64 * 1024)).use { z ->
                    for ((e, name) in entries) {
                        currentCoroutineContext().ensureActive()
                        if (e.file.isDir) {
                            z.putNextEntry(ZipEntry("$name/")); z.closeEntry()
                        } else {
                            t.progress.update { it.copy(current = e.file.name) }
                            z.putNextEntry(ZipEntry(name).apply { if (e.file.modified > 0) time = e.file.modified })
                            p.openRead(e.file.path).use { ins -> pump(ins, z, t) }
                            z.closeEntry()
                            t.progress.update { it.copy(filesDone = it.filesDone + 1) }
                        }
                    }
                }
            } catch (e: Throwable) {
                runCatching { p.delete(target, false) }
                throw e
            }
        }

    /** Makes a local copy of a remote file (for "open with", APK install, ...). Local files are returned as-is. */
    suspend fun fetchToCache(ctx: Context, connId: String, f: VFile): File {
        if (connId == Vfs.LOCAL) return File(f.path)
        val dir = File(ctx.cacheDir, "open").apply { mkdirs() }
        val out = File(dir, f.name)
        if (out.exists() && out.length() == f.size && f.size > 0) return out
        val t = start("Download ${f.name}") { t ->
            t.progress.update { it.copy(bytesTotal = f.size, filesTotal = 1) }
            try {
                Vfs.get(connId).openRead(f.path).use { ins -> FileOutputStream(out).use { o -> pump(ins, o, t) } }
            } catch (e: Throwable) {
                out.delete(); throw e
            }
        }
        try {
            t.job?.join()
        } catch (e: CancellationException) {
            t.cancel(); throw e
        }
        val p = t.progress.value
        if (p.status != TaskStatus.DONE) throw IOException(p.error ?: "Download cancelled")
        return out
    }
}

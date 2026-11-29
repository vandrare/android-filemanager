package app.tvfiles.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ThumbnailUtils
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import app.tvfiles.util.FileTypes
import app.tvfiles.util.Kind
import app.tvfiles.vfs.VFile
import app.tvfiles.vfs.Vfs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

object ImageLoader {
    private const val MAX_BYTES = 80L * 1024 * 1024

    private fun readCapped(ins: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_BYTES) throw IOException("Image is too large")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Decodes an image from any provider, downsampled to roughly fit [reqW] x [reqH] and EXIF-rotated. */
    fun load(connId: String, f: VFile, reqW: Int, reqH: Int): Bitmap {
        val bytes: ByteArray? = if (connId == Vfs.LOCAL) null else Vfs.get(connId).openRead(f.path).use { readCapped(it) }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) else BitmapFactory.decodeFile(f.path, opts)
        if (opts.outWidth <= 0) throw IOException("Unsupported or damaged image")
        var sample = 1
        while (opts.outWidth / (sample * 2) >= reqW && opts.outHeight / (sample * 2) >= reqH) sample *= 2
        val dopts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = (if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, dopts) else BitmapFactory.decodeFile(f.path, dopts))
            ?: throw IOException("Can't decode image")
        val orientation = runCatching {
            val exif = if (bytes != null) ExifInterface(ByteArrayInputStream(bytes)) else ExifInterface(f.path)
            exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val deg = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (deg == 0f) return bmp
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
    }
}

/** Thumbnails for local images and videos (grid view). */
object Thumbs {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val gate = Semaphore(3)

    fun cached(path: String): Bitmap? = cache.get(path)

    suspend fun load(f: VFile): Bitmap? {
        cache.get(f.path)?.let { return it }
        return withContext(Dispatchers.IO) {
            gate.withPermit {
                val bmp = runCatching {
                    when (FileTypes.kind(f)) {
                        Kind.IMAGE -> ImageLoader.load(Vfs.LOCAL, f, 320, 180)
                        Kind.VIDEO -> if (Build.VERSION.SDK_INT >= 29) {
                            ThumbnailUtils.createVideoThumbnail(File(f.path), Size(320, 180), null)
                        } else {
                            @Suppress("DEPRECATION")
                            ThumbnailUtils.createVideoThumbnail(f.path, MediaStore.Images.Thumbnails.MINI_KIND)
                        }
                        else -> null
                    }
                }.getOrNull()
                bmp?.also { cache.put(f.path, it) }
            }
        }
    }
}

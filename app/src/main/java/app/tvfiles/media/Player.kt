package app.tvfiles.media

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import app.tvfiles.data.Prefs
import app.tvfiles.util.FileTypes
import app.tvfiles.util.Kind
import app.tvfiles.vfs.PathUtil
import app.tvfiles.vfs.VFile
import app.tvfiles.vfs.Vfs
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/** Streams any file from any [Vfs] provider into ExoPlayer, with seeking. URIs look like vfs://connId/path. */
class VfsDataSource : BaseDataSource(true) {
    private var uri: Uri? = null
    private var input: InputStream? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val conn = dataSpec.uri.authority ?: throw IOException("Bad URI")
        val path = dataSpec.uri.path ?: "/"
        val key = dataSpec.uri.toString()
        try {
            val p = Vfs.get(conn)
            val size = sizes[key] ?: p.stat(path).size.also { sizes[key] = it }
            input = p.openRead(path, dataSpec.position)
            remaining = when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                size > 0 -> size - dataSpec.position
                else -> C.LENGTH_UNSET.toLong()
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.message, e)
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val want = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val n = input?.read(buffer, offset, want) ?: return C.RESULT_END_OF_INPUT
        if (n < 0) return C.RESULT_END_OF_INPUT
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            input?.close()
        } catch (_: Exception) {
        } finally {
            input = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    class Factory : DataSource.Factory {
        override fun createDataSource(): DataSource = VfsDataSource()
    }

    companion object {
        val sizes = ConcurrentHashMap<String, Long>()
    }
}

/** What the player should play; set just before starting [PlayerActivity]. */
object PlaybackQueue {
    var connId: String = Vfs.LOCAL
        private set
    var files: List<VFile> = emptyList()
        private set
    var index = 0
        private set
    private var siblings: List<VFile> = emptyList()

    fun set(connId: String, files: List<VFile>, index: Int, siblings: List<VFile>) {
        this.connId = connId
        this.files = files
        this.index = index
        this.siblings = siblings
    }

    fun uriOf(connId: String, path: String): Uri =
        Uri.Builder().scheme("vfs").authority(connId).path(path).build()

    fun mediaItems(): List<MediaItem> = files.map { f ->
        val base = PathUtil.baseName(f.name)
        val subs = siblings
            .filter { s -> !s.isDir && FileTypes.kind(s.name) == Kind.SUBTITLE && s.name.startsWith(base) }
            .filter { PathUtil.ext(it.name) in setOf("srt", "vtt", "ass", "ssa") }
            .mapIndexed { i, s ->
                val uri = uriOf(connId, s.path)
                VfsDataSource.sizes[uri.toString()] = s.size
                MediaItem.SubtitleConfiguration.Builder(uri)
                    .setMimeType(
                        when (PathUtil.ext(s.name)) {
                            "srt" -> MimeTypes.APPLICATION_SUBRIP
                            "vtt" -> MimeTypes.TEXT_VTT
                            else -> MimeTypes.TEXT_SSA
                        }
                    )
                    .setLabel(PathUtil.baseName(s.name).removePrefix(base).trim('.', ' ', '_', '-').ifEmpty { "External" })
                    .setSelectionFlags(if (i == 0) C.SELECTION_FLAG_DEFAULT else 0)
                    .build()
            }
        val uri = uriOf(connId, f.path)
        if (f.size > 0) VfsDataSource.sizes[uri.toString()] = f.size
        MediaItem.Builder()
            .setUri(uri)
            .setMediaId(f.path)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(f.name).setDisplayTitle(f.name).build())
            .setSubtitleConfigurations(subs)
            .build()
    }
}

/**
 * Full-screen video / audio player. Remote: OK = show controls, Left/Right = seek 10 s
 * (when controls are hidden), Back = exit. Remembers where you stopped each file.
 */
class PlayerActivity : ComponentActivity() {
    private var player: ExoPlayer? = null
    private lateinit var view: PlayerView
    private val resume by lazy { getSharedPreferences("resume", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val items = PlaybackQueue.mediaItems()
        if (items.isEmpty()) {
            finish(); return
        }
        view = PlayerView(this).apply {
            keepScreenOn = true
            setBackgroundColor(Color.BLACK)
            setShowSubtitleButton(true)
            setShowNextButton(items.size > 1)
            setShowPreviousButton(items.size > 1)
            controllerShowTimeoutMs = 4000
            isFocusable = true
            isFocusableInTouchMode = true
        }
        setContentView(view)
        val p = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(VfsDataSource.Factory()))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        player = p
        view.player = p
        val start = PlaybackQueue.index.coerceIn(0, items.lastIndex)
        val startPos = if (Prefs.current.resumePlayback) resume.getLong(key(items[start].mediaId), 0L) else 0L
        p.setMediaItems(items, start, startPos)
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Toast.makeText(
                    this@PlayerActivity,
                    "Can't play: ${error.errorCodeName}\n${error.cause?.message.orEmpty()}",
                    Toast.LENGTH_LONG,
                ).show()
                if (p.hasNextMediaItem()) {
                    p.seekToNextMediaItem(); p.prepare()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem != null && reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT && Prefs.current.resumePlayback) {
                    val pos = resume.getLong(key(mediaItem.mediaId), 0L)
                    if (pos > 0 && reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) p.seekTo(pos)
                }
                val isAudio = mediaItem?.mediaId?.let { FileTypes.kind(it) == Kind.AUDIO } == true
                view.controllerShowTimeoutMs = if (isAudio) 0 else 4000
                view.controllerHideOnTouch = !isAudio
                if (isAudio) view.showController()
            }
        })
        p.prepare()
        p.playWhenReady = true
        view.requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) finish()
            return true
        }
        val p = player
        if (p != null && event.action == KeyEvent.ACTION_DOWN && !view.isControllerFullyVisible) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { p.seekBack(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { p.seekForward(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun key(id: String) = PlaybackQueue.connId + "|" + id

    private fun savePosition() {
        val p = player ?: return
        val item = p.currentMediaItem ?: return
        val dur = p.duration
        val pos = p.currentPosition
        resume.edit().apply {
            if (dur > 0 && pos > 30_000 && pos < dur * 0.95) putLong(key(item.mediaId), pos)
            else remove(key(item.mediaId))
        }.apply()
    }

    override fun onStop() {
        super.onStop()
        savePosition()
        player?.pause()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }
}

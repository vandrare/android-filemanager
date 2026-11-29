package app.tvfiles.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvfiles.media.ImageLoader
import app.tvfiles.ops.Transfers
import app.tvfiles.util.formatDate
import app.tvfiles.util.formatSize
import app.tvfiles.util.friendlyError
import app.tvfiles.util.toast
import app.tvfiles.vfs.VFile
import app.tvfiles.vfs.Vfs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Full-screen photo viewer. Left/Right = previous/next, OK = slideshow, Up = rotate, Down = info. */
class ImageScreen(private val connId: String, private val files: List<VFile>, startIndex: Int) : Screen() {
    private var index by mutableIntStateOf(startIndex)

    private sealed interface Img {
        data object Loading : Img
        data class Ok(val bmp: Bitmap) : Img
        data class Err(val msg: String) : Img
    }

    @Composable
    override fun Content() {
        if (files.isEmpty()) return
        val f = files[index.coerceIn(0, files.lastIndex)]
        var rotation by remember(index) { mutableFloatStateOf(0f) }
        var slideshow by remember { mutableStateOf(false) }
        var info by remember { mutableStateOf(true) }
        val state by produceState<Img>(Img.Loading, f.path) {
            value = withContext(Dispatchers.IO) {
                try {
                    Img.Ok(ImageLoader.load(connId, f, 1920, 1080))
                } catch (e: Throwable) {
                    Img.Err(if (e is OutOfMemoryError) "Image too large" else friendlyError(e))
                }
            }
        }
        LaunchedEffect(slideshow, index) {
            if (slideshow) {
                delay(5000)
                index = (index + 1) % files.size
            }
        }
        LaunchedEffect(info, index) {
            if (info) { delay(4000); info = false }
        }
        Box(
            Modifier.fillMaxSize().background(Color.Black)
                .focusRequester(autoFocus())
                .onKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                    when (ev.key) {
                        Key.DirectionRight, Key.MediaNext -> { index = (index + 1) % files.size; true }
                        Key.DirectionLeft, Key.MediaPrevious -> { index = (index - 1 + files.size) % files.size; true }
                        Key.DirectionUp -> { rotation = (rotation + 90f) % 360f; true }
                        Key.DirectionDown -> { info = !info; true }
                        Key.DirectionCenter, Key.Enter, Key.MediaPlayPause, Key.MediaPlay -> { slideshow = !slideshow; info = true; true }
                        else -> false
                    }
                }
                .focusable(),
            contentAlignment = Alignment.Center,
        ) {
            when (val s = state) {
                Img.Loading -> CircularProgressIndicator()
                is Img.Err -> Text("Can't show ${f.name}\n${s.msg}", color = Color.White)
                is Img.Ok -> Image(
                    s.bmp.asImageBitmap(), f.name,
                    Modifier.fillMaxSize().rotate(rotation),
                    contentScale = ContentScale.Fit,
                )
            }
            if (info) {
                Surface(
                    color = Color(0xAA000000),
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                ) {
                    Row(Modifier.padding(horizontal = 32.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${f.name}   ${index + 1} / ${files.size}", color = Color.White, modifier = Modifier.weight(1f))
                        Text(
                            "${formatSize(f.size)}  ${formatDate(f.modified)}   " +
                                (if (slideshow) "▶ Slideshow  " else "") + "◀ ▶ browse · OK slideshow · ▲ rotate",
                            color = Color(0xFFCCCCCC), style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

/** Text viewer and simple editor (files up to 2 MB). */
class TextScreen(private val connId: String, private val file: VFile) : Screen() {
    private var text by mutableStateOf<String?>(null)
    private var error by mutableStateOf<String?>(null)
    private var editing by mutableStateOf(false)
    private var draft by mutableStateOf("")
    private var dirty by mutableStateOf(false)

    @Composable
    override fun Content() {
        val nav = LocalNav.current
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        var confirmDiscard by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            if (text != null) return@LaunchedEffect
            try {
                text = withContext(Dispatchers.IO) {
                    Vfs.get(connId).openRead(file.path).use { ins ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(64 * 1024)
                        var total = 0
                        while (total < MAX) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n); total += n
                        }
                        out.toString(Charsets.UTF_8.name()).let { if (total >= MAX) "$it\n\n[… file truncated at 2 MB]" else it }
                    }
                }
            } catch (e: Exception) {
                error = friendlyError(e)
            }
        }
        BackHandler {
            when {
                editing && dirty -> confirmDiscard = true
                editing -> editing = false
                else -> nav.pop()
            }
        }
        val scroll = rememberScrollState()
        Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Description, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(file.name + if (dirty) " •" else "", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f), maxLines = 1)
                val truncated = text?.endsWith("[… file truncated at 2 MB]") == true
                if (!editing) {
                    TvButton("Edit", {
                        draft = text ?: ""; dirty = false; editing = true
                    }, icon = Icons.Filled.Edit, enabled = text != null && !truncated)
                } else {
                    TvButton("Save", {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    Vfs.get(connId).openWrite(file.path).use { it.write(draft.toByteArray(Charsets.UTF_8)) }
                                }
                                text = draft; dirty = false; editing = false
                                Transfers.changed.update { it + 1 }
                                toast(ctx, "Saved")
                            } catch (e: Exception) {
                                toast(ctx, "Save failed: ${friendlyError(e)}")
                            }
                        }
                    }, icon = Icons.Filled.Save)
                    Spacer(Modifier.width(10.dp))
                    TvButton("Cancel", { if (dirty) confirmDiscard = true else editing = false }, icon = Icons.Filled.Close)
                }
            }
            Spacer(Modifier.height(12.dp))
            when {
                error != null -> Text("Can't open: $error", color = MaterialTheme.colorScheme.error)
                text == null -> CircularProgressIndicator()
                editing -> TvTextField(
                    value = draft,
                    onValueChange = { draft = it; dirty = true },
                    singleLine = false,
                    textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 15.sp),
                    modifier = Modifier.fillMaxSize().focusRequester(autoFocus()),
                )
                else -> Box(
                    Modifier.fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        .focusRequester(autoFocus())
                        .onKeyEvent { ev ->
                            if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                            val step = when (ev.key) {
                                Key.DirectionDown -> 120f
                                Key.DirectionUp -> -120f
                                Key.PageDown, Key.DirectionRight, Key.MediaFastForward -> 700f
                                Key.PageUp, Key.DirectionLeft, Key.MediaRewind -> -700f
                                else -> return@onKeyEvent false
                            }
                            if (step < 0 && scroll.value == 0 && ev.key == Key.DirectionUp) return@onKeyEvent false
                            scope.launch { scroll.animateScrollBy(step) }
                            true
                        }
                        .focusable()
                        .verticalScroll(scroll)
                        .padding(16.dp)
                ) {
                    Text(text!!, fontFamily = FontFamily.Monospace, fontSize = 15.sp)
                }
            }
        }
        if (confirmDiscard) {
            ConfirmDialog("Discard changes?", "Your edits to ${file.name} haven't been saved.", "Discard", { confirmDiscard = false }) {
                editing = false; dirty = false
            }
        }
    }

    companion object {
        private const val MAX = 2 * 1024 * 1024
    }
}

package app.tvfiles.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.StatFs
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tvfiles.data.Bookmark
import app.tvfiles.data.Bookmarks
import app.tvfiles.data.Connection
import app.tvfiles.data.Connections
import app.tvfiles.data.CryptoBox
import app.tvfiles.data.Prefs
import app.tvfiles.data.SortBy
import app.tvfiles.media.PlaybackQueue
import app.tvfiles.media.PlayerActivity
import app.tvfiles.media.Thumbs
import app.tvfiles.ops.Transfers
import app.tvfiles.util.FileTypes
import app.tvfiles.util.Kind
import app.tvfiles.util.Opener
import app.tvfiles.util.formatDate
import app.tvfiles.util.formatSize
import app.tvfiles.util.friendlyError
import app.tvfiles.util.sortFiles
import app.tvfiles.util.toast
import app.tvfiles.vfs.NeedPasswordException
import app.tvfiles.vfs.PathUtil
import app.tvfiles.vfs.VFile
import app.tvfiles.vfs.Vfs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class Clip(val connId: String, val files: List<VFile>, val cut: Boolean)

object Clipboard {
    var clip by mutableStateOf<Clip?>(null)
}

fun kindIcon(k: Kind): ImageVector = when (k) {
    Kind.DIR -> Icons.Filled.Folder
    Kind.VIDEO -> Icons.Filled.Movie
    Kind.AUDIO -> Icons.Filled.MusicNote
    Kind.IMAGE -> Icons.Filled.Image
    Kind.TEXT -> Icons.Filled.Description
    Kind.ARCHIVE -> Icons.Filled.FolderZip
    Kind.APK -> Icons.Filled.Android
    Kind.PDF -> Icons.Filled.PictureAsPdf
    Kind.SUBTITLE -> Icons.Filled.Subtitles
    Kind.OTHER -> Icons.Filled.InsertDriveFile
}

fun kindColor(k: Kind): Color = when (k) {
    Kind.DIR -> Color(0xFFFFCA6B)
    Kind.VIDEO -> Color(0xFFFF8A80)
    Kind.AUDIO -> Color(0xFFB388FF)
    Kind.IMAGE -> Color(0xFF80E0A0)
    Kind.ARCHIVE -> Color(0xFFFFB74D)
    Kind.APK -> Color(0xFF9CCC65)
    else -> Color(0xFFB0BEC5)
}

private sealed interface BDialog {
    data class ItemMenu(val f: VFile) : BDialog
    data object NewFolder : BDialog
    data class Rename(val f: VFile) : BDialog
    data class ConfirmDelete(val files: List<VFile>) : BDialog
    data class Props(val f: VFile) : BDialog
    data object Sort : BDialog
    data object Search : BDialog
    data object More : BDialog
    data class Password(val conn: Connection) : BDialog
    data class Compress(val files: List<VFile>) : BDialog
    data class Extract(val f: VFile) : BDialog
    data class Busy(val text: String) : BDialog
}

class BrowserScreen(val connId: String, startPath: String?) : Screen() {
    private var path by mutableStateOf(startPath ?: "")
    private var basePath: String? = startPath
    private var items by mutableStateOf<List<VFile>>(emptyList())
    private var loading by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var reload by mutableIntStateOf(0)
    private var selectMode by mutableStateOf(false)
    private val selected = mutableStateMapOf<String, VFile>()
    private var searchResults by mutableStateOf<List<VFile>?>(null)
    private var searchQuery by mutableStateOf("")
    private var searching by mutableStateOf(false)
    private var searchJob: Job? = null
    private var busyJob: Job? = null
    private var dialog by mutableStateOf<BDialog?>(null)
    private var freeSpace by mutableStateOf<String?>(null)
    private var focusName: String? = null
    private val focusMemory = HashMap<String, String?>()

    private val title: String get() = Vfs.label(connId)

    private suspend fun load() {
        loading = true
        try {
            val p = withContext(Dispatchers.IO) { Vfs.get(connId) }
            if (path.isEmpty()) {
                val root = withContext(Dispatchers.IO) { p.rootPath() }
                basePath = root
                path = root
                return
            }
            val list = withContext(Dispatchers.IO) { p.list(path) }
            items = list
            error = null
            freeSpace = if (connId == Vfs.LOCAL) runCatching { "${formatSize(StatFs(path).availableBytes)} free" }.getOrNull() else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: NeedPasswordException) {
            dialog = BDialog.Password(e.conn)
        } catch (e: Exception) {
            items = emptyList()
            error = friendlyError(e)
        } finally {
            loading = false
        }
    }

    private fun enter(dir: String) {
        focusMemory[path] = focusName
        searchResults = null
        focusName = focusMemory[dir]
        path = dir
    }

    private fun goUp() {
        if (path == "/" || path.isEmpty()) return
        val child = PathUtil.name(path)
        searchResults = null
        path = PathUtil.parent(path)
        focusName = child
    }

    private fun canGoUpOnBack(): Boolean {
        val b = basePath ?: return false
        if (path.isEmpty() || path == b) return false
        return b == "/" || path.startsWith(b.trimEnd('/') + "/")
    }

    private fun onBack(nav: Nav) {
        when {
            selectMode -> exitSelect()
            searchResults != null -> { searchJob?.cancel(); searchResults = null; searching = false }
            canGoUpOnBack() -> goUp()
            else -> nav.pop()
        }
    }

    private fun exitSelect() {
        selectMode = false
        selected.clear()
    }

    private fun toggleSelect(f: VFile) {
        if (selected.containsKey(f.path)) selected.remove(f.path) else selected[f.path] = f
    }

    private fun fetchThen(f: VFile, ctx: Context, scope: CoroutineScope, block: (File) -> Unit) {
        if (connId == Vfs.LOCAL) {
            block(File(f.path)); return
        }
        dialog = BDialog.Busy("Downloading ${f.name}…")
        busyJob = scope.launch {
            try {
                val file = Transfers.fetchToCache(ctx, connId, f)
                dialog = null
                block(file)
            } catch (e: CancellationException) {
                dialog = null
            } catch (e: Exception) {
                dialog = null
                toast(ctx, "Download failed: ${friendlyError(e)}")
            }
        }
    }

    private fun open(f: VFile, list: List<VFile>, ctx: Context, nav: Nav, scope: CoroutineScope) {
        if (f.isDir) {
            enter(f.path); return
        }
        when (FileTypes.kind(f)) {
            Kind.VIDEO, Kind.AUDIO -> {
                val media = list.filter { !it.isDir && FileTypes.kind(it).let { k -> k == Kind.VIDEO || k == Kind.AUDIO } }
                PlaybackQueue.set(connId, media, media.indexOf(f).coerceAtLeast(0), if (searchResults == null) items else list)
                ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
            }
            Kind.IMAGE -> {
                val imgs = list.filter { FileTypes.kind(it) == Kind.IMAGE }
                nav.push(ImageScreen(connId, imgs, imgs.indexOf(f).coerceAtLeast(0)))
            }
            Kind.TEXT, Kind.SUBTITLE -> nav.push(TextScreen(connId, f))
            Kind.ARCHIVE -> dialog = BDialog.Extract(f)
            Kind.APK -> fetchThen(f, ctx, scope) { Opener.installApk(ctx, it) }
            else -> fetchThen(f, ctx, scope) { Opener.openWith(ctx, it, FileTypes.mime(f.name)) }
        }
    }

    private fun runSearch(q: String, scope: CoroutineScope) {
        if (q.isBlank()) return
        searchJob?.cancel()
        searchQuery = q
        searchResults = emptyList()
        searching = true
        val start = path
        val showHidden = Prefs.current.showHidden
        searchJob = scope.launch(Dispatchers.IO) {
            val results = ArrayList<VFile>()
            try {
                val p = Vfs.get(connId)
                val queue = ArrayDeque(listOf(start))
                while (queue.isNotEmpty() && results.size < 2000) {
                    ensureActive()
                    val dir = queue.removeFirst()
                    val list = runCatching { p.list(dir) }.getOrNull() ?: continue
                    var added = false
                    for (f in list) {
                        if (!showHidden && f.hidden) continue
                        if (f.name.contains(q, ignoreCase = true)) { results += f; added = true }
                        if (f.isDir) queue += f.path
                    }
                    if (added) searchResults = results.toList()
                }
            } finally {
                searching = false
            }
        }
    }

    private fun paste() {
        val c = Clipboard.clip ?: return
        Transfers.copy(c.connId, c.files, connId, path, c.cut)
        if (c.cut) Clipboard.clip = null
    }

    @Composable
    override fun Content() {
        val nav = LocalNav.current
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        val settings by Prefs.flow.collectAsState()
        val changed by Transfers.changed.collectAsState()
        val tasks by Transfers.tasks.collectAsState()
        val active = tasks.count { it.isActive }

        LaunchedEffect(path, reload, changed) { load() }
        val shown = remember(items, settings, searchResults) { searchResults ?: sortFiles(items, settings) }
        BackHandler { onBack(nav) }

        val onOpen: (VFile) -> Unit = { f -> if (selectMode) toggleSelect(f) else open(f, shown, ctx, nav, scope) }
        val onMenu: (VFile) -> Unit = { f -> dialog = BDialog.ItemMenu(f) }

        Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 20.dp)) {
            // Header
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (connId == Vfs.LOCAL) Icons.Filled.Storage else Icons.Filled.Lan, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1)
                Spacer(Modifier.width(14.dp))
                Text(
                    if (searchResults != null) "Search “$searchQuery” in $path" else path,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (loading || searching) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
            Spacer(Modifier.height(10.dp))

            // Action bar
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp, horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (selectMode) {
                    Text("${selected.size} selected", style = MaterialTheme.typography.titleMedium)
                    TvButton("Done", { exitSelect() }, icon = Icons.Filled.Close)
                    TvButton("All", {
                        if (selected.size == shown.size) selected.clear() else shown.forEach { selected[it.path] = it }
                    }, icon = Icons.Filled.SelectAll)
                    val sel = selected.values.toList()
                    TvButton("Copy", {
                        Clipboard.clip = Clip(connId, sel, false); exitSelect(); toast(ctx, "Copied ${sel.size} item(s). Go to a folder and press Paste.")
                    }, icon = Icons.Filled.ContentCopy, enabled = sel.isNotEmpty())
                    TvButton("Cut", {
                        Clipboard.clip = Clip(connId, sel, true); exitSelect(); toast(ctx, "Cut ${sel.size} item(s). Go to a folder and press Paste.")
                    }, icon = Icons.Filled.ContentCut, enabled = sel.isNotEmpty())
                    TvButton("Delete", {
                        if (settings.confirmDelete) dialog = BDialog.ConfirmDelete(sel) else { Transfers.delete(connId, sel); exitSelect() }
                    }, icon = Icons.Filled.Delete, enabled = sel.isNotEmpty())
                    TvButton("Zip", { dialog = BDialog.Compress(sel) }, icon = Icons.Filled.FolderZip, enabled = sel.isNotEmpty())
                } else {
                    TvButton("Up", { goUp() }, icon = Icons.Filled.ArrowUpward, enabled = path != "/" && path.isNotEmpty())
                    TvButton("", { reload++ }, icon = Icons.Filled.Refresh)
                    Clipboard.clip?.let { c ->
                        TvButton("Paste ${c.files.size}", { paste() }, icon = Icons.Filled.ContentPaste, onLongClick = { Clipboard.clip = null })
                    }
                    TvButton("New folder", { dialog = BDialog.NewFolder }, icon = Icons.Filled.CreateNewFolder)
                    TvButton("Select", { selectMode = true }, icon = Icons.Filled.Checklist)
                    TvButton("Search", { dialog = BDialog.Search }, icon = Icons.Filled.Search)
                    TvButton("Sort", { dialog = BDialog.Sort }, icon = Icons.Filled.Sort)
                    TvButton(
                        if (settings.grid) "List" else "Grid",
                        { Prefs.update { it.copy(grid = !it.grid) } },
                        icon = if (settings.grid) Icons.Filled.ViewList else Icons.Filled.GridView,
                    )
                    TvButton("More", { dialog = BDialog.More }, icon = Icons.Filled.MoreHoriz)
                    if (active > 0) TvButton("$active running", { nav.push(TransfersScreen()) }, icon = Icons.Filled.SwapVert)
                }
            }
            Spacer(Modifier.height(6.dp))

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    error != null && shown.isEmpty() -> ErrorView(error!!, connId != Vfs.LOCAL, { reload++ }) {
                        Connections.get(connId)?.let { nav.push(ConnectionEditScreen(it)) }
                    }
                    shown.isEmpty() && !loading && !searching -> Text(
                        if (searchResults != null) "No matches" else "This folder is empty",
                        modifier = Modifier.align(Alignment.Center).alpha(0.6f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    settings.grid -> FileGrid(shown, settings.thumbnails, onOpen, onMenu)
                    else -> FileList(shown, onOpen, onMenu)
                }
            }

            // Status bar
            Row(Modifier.padding(top = 6.dp)) {
                val dirs = shown.count { it.isDir }
                Text(
                    "${shown.size - dirs} files, $dirs folders" + (freeSpace?.let { " · $it" } ?: "") +
                        (Clipboard.clip?.let { " · Clipboard: ${it.files.size} item(s)${if (it.cut) " (cut)" else ""}" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.alpha(0.65f).weight(1f),
                )
                Text("Hold OK / Menu: options", style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.45f))
            }
        }

        Dialogs(ctx, nav, scope, shown)
    }

    @Composable
    private fun ErrorView(msg: String, network: Boolean, retry: () -> Unit, edit: () -> Unit) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(Icons.Filled.ErrorOutline, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(12.dp))
            Text(msg, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvButton("Retry", retry, icon = Icons.Filled.Refresh, focusRequester = autoFocus(msg))
                if (network) TvButton("Edit connection", edit, icon = Icons.Filled.Edit)
                if (path != "/" && path.isNotEmpty()) TvButton("Up", { goUp() }, icon = Icons.Filled.ArrowUpward)
            }
        }
    }

    @Composable
    private fun FileList(files: List<VFile>, onOpen: (VFile) -> Unit, onMenu: (VFile) -> Unit) {
        val state = rememberLazyListState()
        val fr = remember { FocusRequester() }
        val target = files.indexOfFirst { it.name == focusName }.coerceAtLeast(0)
        LaunchedEffect(files) {
            if (files.isEmpty()) return@LaunchedEffect
            if (target !in state.layoutInfo.visibleItemsInfo.map { it.index }) state.scrollToItem((target - 3).coerceAtLeast(0))
            delay(40)
            runCatching { fr.requestFocus() }
        }
        LazyColumn(state = state, contentPadding = PaddingValues(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            itemsIndexed(files, key = { _, f -> f.path }) { i, f ->
                FileRow(
                    f = f,
                    showPath = searchResults != null,
                    focusRequester = if (i == target) fr else null,
                    onFocus = { focusName = f.name },
                    onClick = { onOpen(f) },
                    onLongClick = { onMenu(f) },
                )
            }
        }
    }

    @Composable
    private fun FileRow(
        f: VFile, showPath: Boolean, focusRequester: FocusRequester?,
        onFocus: () -> Unit, onClick: () -> Unit, onLongClick: () -> Unit,
    ) {
        val kind = FileTypes.kind(f)
        val isSel = selected.containsKey(f.path)
        FocusBox(
            onClick = onClick, onLongClick = onLongClick, focusRequester = focusRequester, onFocus = onFocus,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            idleColor = Color.Transparent,
            selected = isSel,
            scaleOnFocus = 1.01f,
        ) { focused ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                if (selectMode) {
                    Icon(if (isSel) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank, null)
                    Spacer(Modifier.width(12.dp))
                }
                Icon(kindIcon(kind), null, Modifier.size(28.dp), tint = if (focused) LocalContentColor.current else kindColor(kind))
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(f.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (showPath) {
                        Text(PathUtil.parent(f.path), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.alpha(0.7f))
                    }
                }
                Text(if (f.isDir) "" else formatSize(f.size), Modifier.width(100.dp), textAlign = TextAlign.End,
                    style = MaterialTheme.typography.bodyMedium)
                Text(formatDate(f.modified), Modifier.width(170.dp), textAlign = TextAlign.End,
                    style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            }
        }
    }

    @Composable
    private fun FileGrid(files: List<VFile>, thumbs: Boolean, onOpen: (VFile) -> Unit, onMenu: (VFile) -> Unit) {
        val state = rememberLazyGridState()
        val fr = remember { FocusRequester() }
        val target = files.indexOfFirst { it.name == focusName }.coerceAtLeast(0)
        LaunchedEffect(files) {
            if (files.isEmpty()) return@LaunchedEffect
            if (target !in state.layoutInfo.visibleItemsInfo.map { it.index }) state.scrollToItem(target)
            delay(40)
            runCatching { fr.requestFocus() }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(170.dp),
            state = state,
            contentPadding = PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            itemsIndexed(files, key = { _, f -> f.path }) { i, f ->
                val kind = FileTypes.kind(f)
                val isSel = selected.containsKey(f.path)
                FocusBox(
                    onClick = { onOpen(f) }, onLongClick = { onMenu(f) },
                    focusRequester = if (i == target) fr else null, onFocus = { focusName = f.name },
                    modifier = Modifier.height(150.dp), selected = isSel, scaleOnFocus = 1.06f,
                ) { focused ->
                    Column(Modifier.fillMaxSize().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            var bmp by remember(f.path) { mutableStateOf<Bitmap?>(Thumbs.cached(f.path)) }
                            if (thumbs && connId == Vfs.LOCAL && (kind == Kind.IMAGE || kind == Kind.VIDEO)) {
                                LaunchedEffect(f.path) { if (bmp == null) bmp = Thumbs.load(f) }
                            }
                            val b = bmp
                            if (b != null) {
                                Image(b.asImageBitmap(), null, Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
                            } else {
                                Icon(kindIcon(kind), null, Modifier.size(52.dp), tint = if (focused) LocalContentColor.current else kindColor(kind))
                            }
                            if (selectMode) {
                                Icon(
                                    if (isSel) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank, null,
                                    Modifier.align(Alignment.TopStart).background(Color(0x88000000), RoundedCornerShape(4.dp)),
                                )
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(f.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }

    @Composable
    private fun Dialogs(ctx: Context, nav: Nav, scope: CoroutineScope, shown: List<VFile>) {
        val close = { dialog = null }
        when (val d = dialog) {
            null -> {}
            is BDialog.ItemMenu -> {
                val f = d.f
                val kind = FileTypes.kind(f)
                val menu = buildList {
                    add(MenuItem(if (f.isDir) "Open folder" else "Open", Icons.Filled.OpenInNew) { open(f, shown, ctx, nav, scope) })
                    if (!f.isDir) add(MenuItem("Open with another app…", Icons.Filled.Launch) {
                        fetchThen(f, ctx, scope) { Opener.openWith(ctx, it, FileTypes.mime(f.name)) }
                    })
                    if (kind == Kind.ARCHIVE) add(MenuItem("Extract…", Icons.Filled.Unarchive) { dialog = BDialog.Extract(f) })
                    if (kind == Kind.APK) add(MenuItem("Install app", Icons.Filled.InstallMobile) {
                        fetchThen(f, ctx, scope) { Opener.installApk(ctx, it) }
                    })
                    if (kind == Kind.TEXT || kind == Kind.OTHER || kind == Kind.SUBTITLE) {
                        add(MenuItem("Open as text", Icons.Filled.Description) { nav.push(TextScreen(connId, f)) })
                    }
                    add(MenuItem("Copy", Icons.Filled.ContentCopy) {
                        Clipboard.clip = Clip(connId, listOf(f), false); toast(ctx, "Copied. Go to a folder and press Paste.")
                    })
                    add(MenuItem("Cut (move)", Icons.Filled.ContentCut) {
                        Clipboard.clip = Clip(connId, listOf(f), true); toast(ctx, "Cut. Go to a folder and press Paste.")
                    })
                    add(MenuItem("Rename", Icons.Filled.DriveFileRenameOutline) { dialog = BDialog.Rename(f) })
                    add(MenuItem("Delete", Icons.Filled.Delete) {
                        if (Prefs.current.confirmDelete) dialog = BDialog.ConfirmDelete(listOf(f)) else Transfers.delete(connId, listOf(f))
                    })
                    add(MenuItem("Compress to ZIP", Icons.Filled.FolderZip) { dialog = BDialog.Compress(listOf(f)) })
                    add(MenuItem("Select", Icons.Filled.Checklist) { selectMode = true; selected[f.path] = f })
                    if (f.isDir) add(MenuItem("Add bookmark", Icons.Filled.BookmarkAdd) {
                        Bookmarks.add(Bookmark(f.name, connId, f.path)); toast(ctx, "Bookmarked ${f.name}")
                    })
                    if (f.isDir && connId == Vfs.LOCAL) add(MenuItem("Share folder over web", Icons.Filled.Language) {
                        nav.push(WebShareScreen(f.path))
                    })
                    if (searchResults != null) add(MenuItem("Go to containing folder", Icons.Filled.FolderOpen) {
                        searchJob?.cancel(); searchResults = null; focusName = f.name; path = PathUtil.parent(f.path)
                    })
                    add(MenuItem("Properties", Icons.Filled.Info) { dialog = BDialog.Props(f) })
                }
                MenuDialog(f.name, menu, close)
            }
            BDialog.NewFolder -> InputDialog("New folder", "New folder", "Folder name", onDismiss = close) { name ->
                dialog = null
                val n = name.trim()
                if (n.isEmpty()) return@InputDialog
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { Vfs.get(connId).mkdir(PathUtil.join(path, n)) }
                        focusName = n; reload++
                    } catch (e: Exception) {
                        toast(ctx, "Couldn't create folder: ${friendlyError(e)}")
                    }
                }
            }
            is BDialog.Rename -> InputDialog("Rename", d.f.name, "New name", selectBaseName = !d.f.isDir, onDismiss = close) { name ->
                dialog = null
                val n = name.trim()
                if (n.isEmpty() || n == d.f.name || n.contains('/')) return@InputDialog
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { Vfs.get(connId).rename(d.f.path, PathUtil.join(PathUtil.parent(d.f.path), n)) }
                        focusName = n; reload++
                    } catch (e: Exception) {
                        toast(ctx, "Rename failed: ${friendlyError(e)}")
                    }
                }
            }
            is BDialog.ConfirmDelete -> ConfirmDialog(
                "Delete?",
                if (d.files.size == 1) "Permanently delete “${d.files[0].name}”${if (d.files[0].isDir) " and everything in it" else ""}?"
                else "Permanently delete ${d.files.size} items?",
                "Delete", close,
            ) {
                Transfers.delete(connId, d.files); exitSelect()
            }
            is BDialog.Props -> PropsDialog(d.f, close)
            BDialog.Sort -> TvDialog("Sort by", close) {
                val s by Prefs.flow.collectAsState()
                val fr = autoFocus()
                SortBy.entries.forEachIndexed { i, sb ->
                    ToggleRow(sb.label, s.sortBy == sb, if (i == 0) Modifier.focusRequester(fr) else Modifier) {
                        Prefs.update { it.copy(sortBy = sb) }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                ToggleRow("Descending", s.sortDesc) { Prefs.update { it.copy(sortDesc = !it.sortDesc) } }
                ToggleRow("Folders first", s.foldersFirst) { Prefs.update { it.copy(foldersFirst = !it.foldersFirst) } }
                ToggleRow("Show hidden files", s.showHidden) { Prefs.update { it.copy(showHidden = !it.showHidden) } }
                TvButton("Close", close, Modifier.padding(top = 12.dp))
            }
            BDialog.Search -> InputDialog("Search in this folder and subfolders", searchQuery, "File name contains…", confirm = "Search", onDismiss = close) { q ->
                dialog = null
                runSearch(q.trim(), scope)
            }
            BDialog.More -> {
                val menu = buildList {
                    add(MenuItem(if (Prefs.current.showHidden) "Hide hidden files" else "Show hidden files", Icons.Filled.Visibility) {
                        Prefs.update { it.copy(showHidden = !it.showHidden) }
                    })
                    add(MenuItem("Bookmark this folder", Icons.Filled.BookmarkAdd) {
                        Bookmarks.add(Bookmark(PathUtil.name(path).ifEmpty { title }, connId, path)); toast(ctx, "Bookmarked")
                    })
                    add(MenuItem("Folder properties", Icons.Filled.Info) {
                        dialog = BDialog.Props(VFile(PathUtil.name(path).ifEmpty { "/" }, path, true))
                    })
                    if (connId == Vfs.LOCAL) add(MenuItem("Share this folder over web", Icons.Filled.Language) { nav.push(WebShareScreen(path)) })
                    add(MenuItem("Go to top level (/)", Icons.Filled.VerticalAlignTop) { enter("/") })
                    if (Clipboard.clip != null) add(MenuItem("Clear clipboard", Icons.Filled.ClearAll) { Clipboard.clip = null })
                    if (connId != Vfs.LOCAL) {
                        add(MenuItem("Edit connection", Icons.Filled.Edit) { Connections.get(connId)?.let { nav.push(ConnectionEditScreen(it)) } })
                        add(MenuItem("Reconnect", Icons.Filled.Sync) { Vfs.invalidate(connId); reload++ })
                    }
                    add(MenuItem("Transfers", Icons.Filled.SwapVert) { nav.push(TransfersScreen()) })
                    add(MenuItem("Home", Icons.Filled.Home) { while (nav.stack.size > 1) nav.pop() })
                }
                MenuDialog("More", menu, close)
            }
            is BDialog.Password -> {
                var remember by remember { mutableStateOf(true) }
                InputDialog(
                    "Password for ${d.conn.name}", "", "Password for ${d.conn.username.ifBlank { "user" }}@${d.conn.host}",
                    password = true, confirm = "Connect",
                    extra = { ToggleRow("Remember password (encrypted on this TV)", remember) { remember = !remember } },
                    onDismiss = { dialog = null; nav.pop() },
                ) { pw ->
                    dialog = null
                    if (remember) {
                        Connections.save(d.conn.copy(savePassword = true, passwordEnc = CryptoBox.encrypt(pw)))
                        Vfs.invalidate(d.conn.id)
                    } else {
                        Vfs.setSessionPassword(d.conn.id, pw)
                    }
                    reload++
                }
            }
            is BDialog.Compress -> {
                val def = (if (d.files.size == 1) PathUtil.baseName(d.files[0].name) else PathUtil.name(path).ifEmpty { "archive" }) + ".zip"
                InputDialog("Create ZIP archive", def, "Archive name", selectBaseName = true, confirm = "Create", onDismiss = close) { name ->
                    dialog = null
                    val n = name.trim().let { if (it.endsWith(".zip", true)) it else "$it.zip" }
                    Transfers.compress(connId, d.files, path, n)
                    exitSelect()
                    toast(ctx, "Compressing in background - see Transfers")
                }
            }
            is BDialog.Extract -> MenuDialog("Extract ${d.f.name}", listOf(
                MenuItem("Extract to folder “${PathUtil.baseName(d.f.name)}”", Icons.Filled.CreateNewFolder) {
                    Transfers.extract(connId, d.f, PathUtil.parent(d.f.path), intoFolder = true)
                    toast(ctx, "Extracting in background - see Transfers")
                },
                MenuItem("Extract here", Icons.Filled.Unarchive) {
                    Transfers.extract(connId, d.f, PathUtil.parent(d.f.path), intoFolder = false)
                    toast(ctx, "Extracting in background - see Transfers")
                },
                MenuItem("Open with another app…", Icons.Filled.Launch) {
                    fetchThen(d.f, ctx, scope) { Opener.openWith(ctx, it, FileTypes.mime(d.f.name)) }
                },
            ), close)
            is BDialog.Busy -> BusyDialog(d.text) { busyJob?.cancel(); dialog = null }
        }
    }

    @Composable
    private fun PropsDialog(f: VFile, onDismiss: () -> Unit) {
        var size by remember { mutableStateOf(if (f.isDir) null else f.size) }
        var counts by remember { mutableStateOf("") }
        var done by remember { mutableStateOf(!f.isDir) }
        if (f.isDir) LaunchedEffect(f.path) {
            withContext(Dispatchers.IO) {
                val p = Vfs.get(connId)
                var total = 0L
                var files = 0
                var dirs = 0
                val queue = ArrayDeque(listOf(f.path))
                try {
                    while (queue.isNotEmpty()) {
                        ensureActive()
                        val list = runCatching { p.list(queue.removeFirst()) }.getOrNull() ?: continue
                        for (c in list) {
                            if (c.isDir) { dirs++; queue += c.path } else { files++; total += c.size }
                        }
                        size = total; counts = "$files files, $dirs folders"
                    }
                } finally {
                    done = true
                }
            }
        }
        TvDialog(f.name, onDismiss) {
            @Composable
            fun line(k: String, v: String) {
                Row(Modifier.padding(vertical = 4.dp)) {
                    Text(k, Modifier.width(140.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(v, style = MaterialTheme.typography.bodyLarge)
                }
            }
            line("Location", "${Vfs.label(connId)}: ${PathUtil.parent(f.path)}")
            line("Type", if (f.isDir) "Folder" else FileTypes.mime(f.name))
            line("Size", (size?.let { "${formatSize(it)} (${"%,d".format(it)} bytes)" } ?: "…") + if (!done) " (counting)" else "")
            if (counts.isNotEmpty()) line("Contains", counts)
            if (f.modified > 0) line("Modified", formatDate(f.modified))
            if (connId == Vfs.LOCAL) {
                val jf = File(f.path)
                line("Permissions", (if (jf.canRead()) "read " else "") + (if (jf.canWrite()) "write" else "") + if (f.hidden) " · hidden" else "")
            }
            TvButton("Close", onDismiss, Modifier.padding(top = 16.dp), focusRequester = autoFocus())
        }
    }
}


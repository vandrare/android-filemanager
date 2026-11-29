package app.tvfiles.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tvfiles.data.Bookmark
import app.tvfiles.data.Bookmarks
import app.tvfiles.data.Connection
import app.tvfiles.data.Connections
import app.tvfiles.data.Proto
import app.tvfiles.net.WebShare
import app.tvfiles.ops.Transfers
import app.tvfiles.util.Perms
import app.tvfiles.util.StorageRoots
import app.tvfiles.util.formatSize
import app.tvfiles.vfs.Vfs
import kotlinx.coroutines.delay
import java.io.File

fun protoIcon(p: Proto): ImageVector = when (p) {
    Proto.SMB -> Icons.Filled.Computer
    Proto.FTP, Proto.FTPS -> Icons.Filled.Dns
    Proto.SFTP -> Icons.Filled.Terminal
    Proto.WEBDAV, Proto.WEBDAVS -> Icons.Filled.Cloud
}

@Composable
private fun HomeCard(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    focusRequester: FocusRequester? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    FocusBox(
        onClick = onClick,
        onLongClick = onLongClick,
        focusRequester = focusRequester,
        modifier = Modifier.size(width = 220.dp, height = 124.dp),
        shape = RoundedCornerShape(16.dp),
        scaleOnFocus = 1.07f,
    ) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Icon(icon, null, Modifier.size(34.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) {
                    Text(
                        subtitle, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.alpha(0.8f),
                    )
                }
            }
        }
    }
}

@Composable
private fun CardRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 10.dp, horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        content = content,
    )
}

class HomeScreen : Screen() {
    @Composable
    override fun Content() {
        val nav = LocalNav.current
        val act = LocalMainActivity.current
        val granted by act.storageGranted
        val conns by Connections.list.collectAsState()
        val bookmarks by Bookmarks.list.collectAsState()
        val tasks by Transfers.tasks.collectAsState()
        val changed by Transfers.changed.collectAsState()
        val web by WebShare.running.collectAsState()
        val roots = remember(granted, changed) { StorageRoots.list(act) }
        val active = tasks.count { it.isActive }
        var connMenu by remember { mutableStateOf<Connection?>(null) }
        var bmMenu by remember { mutableStateOf<Bookmark?>(null) }
        var confirmDeleteConn by remember { mutableStateOf<Connection?>(null) }
        var showPermHelp by remember { mutableStateOf(false) }
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) { delay(80); runCatching { first.requestFocus() } }

        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 48.dp, vertical = 28.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.FolderOpen, null, Modifier.size(38.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(14.dp))
                Text("TV File Manager", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                if (active > 0) Text("$active transfer(s) running   ", color = MaterialTheme.colorScheme.primary)
                if (web != null) Text("Web share ON", color = MaterialTheme.colorScheme.primary)
            }

            if (!granted) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 20.dp),
                ) {
                    Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Warning, null)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Storage access is needed to manage files on this TV", style = MaterialTheme.typography.titleMedium)
                            Text("Network shares work without it.", style = MaterialTheme.typography.bodySmall)
                        }
                        TvButton("Grant access", {
                            if (!Perms.request(act)) showPermHelp = true
                        }, icon = Icons.Filled.LockOpen, focusRequester = first)
                    }
                }
            }

            SectionTitle("Storage")
            CardRow {
                roots.forEachIndexed { i, r ->
                    val icon = when {
                        r.path == "/" -> Icons.Filled.DeveloperBoard
                        r.removable && r.name.contains("SD", true) -> Icons.Filled.SdCard
                        r.removable -> Icons.Filled.Usb
                        else -> Icons.Filled.Storage
                    }
                    val sub = if (r.total > 0) "${formatSize(r.free)} free of ${formatSize(r.total)}" else r.path
                    HomeCard(icon, r.name, sub, focusRequester = if (i == 0 && granted) first else null) {
                        nav.push(BrowserScreen(Vfs.LOCAL, r.path))
                    }
                }
            }

            SectionTitle("Quick access")
            CardRow {
                StorageRoots.quickAccess().filter { File(it.second).isDirectory }.forEach { (label, path) ->
                    val icon = when (label) {
                        "Downloads" -> Icons.Filled.Download
                        "Movies" -> Icons.Filled.Movie
                        "Music" -> Icons.Filled.MusicNote
                        "Pictures" -> Icons.Filled.Image
                        "Camera (DCIM)" -> Icons.Filled.PhotoCamera
                        else -> Icons.Filled.Description
                    }
                    HomeCard(icon, label, null) { nav.push(BrowserScreen(Vfs.LOCAL, path)) }
                }
            }

            SectionTitle("Network")
            CardRow {
                conns.forEach { c ->
                    HomeCard(
                        protoIcon(c.proto), c.name.ifBlank { c.host }, "${c.proto.short} · ${c.host}",
                        onLongClick = { connMenu = c },
                    ) { nav.push(BrowserScreen(c.id, null)) }
                }
                HomeCard(Icons.Filled.Add, "Add server", "SMB, FTP, SFTP, WebDAV") {
                    nav.push(ConnectionEditScreen(null))
                }
                HomeCard(Icons.Filled.Radar, "Scan network", "Find shares automatically") {
                    nav.push(DiscoverScreen())
                }
            }
            if (conns.isNotEmpty()) {
                Text(
                    "Tip: hold OK (or press Menu) on a server to edit or delete it.",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.6f).padding(start = 6.dp),
                )
            }

            if (bookmarks.isNotEmpty()) {
                SectionTitle("Bookmarks")
                CardRow {
                    bookmarks.forEach { b ->
                        HomeCard(Icons.Filled.Bookmark, b.name, "${Vfs.label(b.connId)} · ${b.path}", onLongClick = { bmMenu = b }) {
                            nav.push(BrowserScreen(b.connId, b.path))
                        }
                    }
                }
            }

            SectionTitle("Tools")
            CardRow {
                HomeCard(Icons.Filled.SwapVert, "Transfers", if (active > 0) "$active running" else "${tasks.size} recent") {
                    nav.push(TransfersScreen())
                }
                HomeCard(Icons.Filled.Language, "Web share", if (web != null) "Running - tap for address" else "Send files from phone / PC") {
                    nav.push(WebShareScreen(null))
                }
                HomeCard(Icons.Filled.Settings, "Settings", null) { nav.push(SettingsScreen()) }
            }
            Spacer(Modifier.height(40.dp))
        }

        connMenu?.let { c ->
            MenuDialog(c.name, listOf(
                MenuItem("Open", Icons.Filled.FolderOpen) { nav.push(BrowserScreen(c.id, null)) },
                MenuItem("Edit", Icons.Filled.Edit) { nav.push(ConnectionEditScreen(c)) },
                MenuItem("Disconnect", Icons.Filled.LinkOff) { Vfs.invalidate(c.id) },
                MenuItem("Delete", Icons.Filled.Delete) { confirmDeleteConn = c },
            )) { connMenu = null }
        }
        confirmDeleteConn?.let { c ->
            ConfirmDialog("Delete server?", "Remove “${c.name}” and its saved password?", "Delete", { confirmDeleteConn = null }) {
                Vfs.invalidate(c.id); Connections.delete(c.id)
            }
        }
        bmMenu?.let { b ->
            MenuDialog(b.name, listOf(
                MenuItem("Open", Icons.Filled.FolderOpen) { nav.push(BrowserScreen(b.connId, b.path)) },
                MenuItem("Remove bookmark", Icons.Filled.BookmarkRemove) { Bookmarks.remove(b) },
            )) { bmMenu = null }
        }
        if (showPermHelp) {
            TvDialog("Grant storage access", { showPermHelp = false }) {
                Text(
                    "This TV has no screen for granting \"All files access\". Connect a computer with adb and run:\n\n" +
                        "adb shell appops set --uid ${act.packageName} MANAGE_EXTERNAL_STORAGE allow\n\n" +
                        "Then come back to the app.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                TvButton("OK", { showPermHelp = false }, Modifier.padding(top = 16.dp), focusRequester = autoFocus())
            }
        }
    }
}

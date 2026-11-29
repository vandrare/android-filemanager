package app.tvfiles.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvfiles.data.Conflict
import app.tvfiles.data.Prefs
import app.tvfiles.net.WebShare
import app.tvfiles.ops.TaskStatus
import app.tvfiles.ops.TransferTask
import app.tvfiles.ops.Transfers
import app.tvfiles.util.StorageRoots
import app.tvfiles.util.formatSize
import app.tvfiles.util.toast
import java.io.File

class TransfersScreen : Screen() {
    @Composable
    override fun Content() {
        val tasks by Transfers.tasks.collectAsState()
        Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Transfers", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                TvButton("Clear finished", { Transfers.clearFinished() }, icon = Icons.Filled.ClearAll, focusRequester = autoFocus())
            }
            Spacer(Modifier.height(12.dp))
            if (tasks.isEmpty()) Text("No transfers yet. Copy, move, zip and delete jobs show up here.", Modifier.alpha(0.7f))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(4.dp)) {
                items(tasks.reversed(), key = { it.id }) { TaskCard(it) }
            }
        }
    }

    @Composable
    private fun TaskCard(t: TransferTask) {
        val p by t.progress.collectAsState()
        Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when (p.status) {
                        TaskStatus.RUNNING -> Icons.Filled.Sync
                        TaskStatus.DONE -> Icons.Filled.CheckCircle
                        TaskStatus.FAILED -> Icons.Filled.Error
                        TaskStatus.CANCELLED -> Icons.Filled.Cancel
                    }, null,
                    tint = when (p.status) {
                        TaskStatus.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.primary
                    },
                )
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.title, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    val detail = buildString {
                        when (p.status) {
                            TaskStatus.RUNNING -> {
                                if (p.bytesTotal > 0) append("${formatSize(p.bytesDone)} of ${formatSize(p.bytesTotal)}")
                                else if (p.bytesDone > 0) append(formatSize(p.bytesDone))
                                if (p.filesTotal > 0) append("  ·  ${p.filesDone}/${p.filesTotal} files")
                                if (p.current.isNotEmpty()) append("  ·  ${p.current}")
                            }
                            TaskStatus.DONE -> append("Done" + if (p.bytesDone > 0) " · ${formatSize(p.bytesDone)}" else "")
                            TaskStatus.FAILED -> append("Failed: ${p.error}")
                            TaskStatus.CANCELLED -> append("Cancelled")
                        }
                    }
                    Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                    if (p.status == TaskStatus.RUNNING) {
                        Spacer(Modifier.height(6.dp))
                        if (p.bytesTotal > 0) {
                            LinearProgressIndicator(
                                progress = { (p.bytesDone.toFloat() / p.bytesTotal).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                if (p.status == TaskStatus.RUNNING) {
                    Spacer(Modifier.width(16.dp))
                    TvButton("Cancel", { t.cancel() }, icon = Icons.Filled.Close)
                }
            }
        }
    }
}

class SettingsScreen : Screen() {
    @Composable
    override fun Content() {
        val s by Prefs.flow.collectAsState()
        val ctx = LocalContext.current
        var pinDialog by remember { mutableStateOf(false) }
        var portDialog by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 56.dp, vertical = 28.dp)) {
            Text("Settings", style = MaterialTheme.typography.headlineSmall)

            SectionTitle("Browsing")
            ToggleRow("Show hidden files", s.showHidden, Modifier.then(Modifier)) { Prefs.update { it.copy(showHidden = !it.showHidden) } }
            ToggleRow("Folders first", s.foldersFirst) { Prefs.update { it.copy(foldersFirst = !it.foldersFirst) } }
            ToggleRow("Grid view by default", s.grid) { Prefs.update { it.copy(grid = !it.grid) } }
            ToggleRow("Thumbnails in grid view (local files)", s.thumbnails) { Prefs.update { it.copy(thumbnails = !it.thumbnails) } }

            SectionTitle("File operations")
            ToggleRow("Ask before deleting", s.confirmDelete) { Prefs.update { it.copy(confirmDelete = !it.confirmDelete) } }
            ValueRow("When a file already exists", s.conflict.label) {
                Prefs.update { it.copy(conflict = Conflict.entries[(it.conflict.ordinal + 1) % Conflict.entries.size]) }
            }

            SectionTitle("Playback")
            ToggleRow("Resume videos where I left off", s.resumePlayback) { Prefs.update { it.copy(resumePlayback = !it.resumePlayback) } }

            SectionTitle("Web share")
            ValueRow("Port", s.webPort.toString()) { portDialog = true }

            SectionTitle("Security")
            ValueRow("App PIN lock", if (s.pinHash == null) "Off" else "On") { pinDialog = true }
            Text(
                "Saved server passwords are always encrypted with a key that lives in the TV's hardware keystore. " +
                    "A PIN also stops other people in the house from opening your shares through this app.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.65f).padding(horizontal = 16.dp),
            )

            SectionTitle("Storage")
            ValueRow("Clear download cache", formatSize(File(ctx.cacheDir, "open").walkBottomUp().filter { it.isFile }.sumOf { it.length() })) {
                File(ctx.cacheDir, "open").deleteRecursively()
                toast(ctx, "Cache cleared")
                Prefs.update { it.copy() }
            }

            SectionTitle("About")
            Text("TV File Manager 1.0 · SMB · FTP/FTPS · SFTP · WebDAV", modifier = Modifier.padding(horizontal = 16.dp).alpha(0.7f))
            Spacer(Modifier.height(60.dp))
        }

        if (pinDialog) {
            InputDialog(
                if (s.pinHash == null) "Set a PIN" else "Change PIN (leave empty to turn off)",
                "", "4-12 digits", password = true, numeric = true, onDismiss = { pinDialog = false },
            ) { pin ->
                pinDialog = false
                val digits = pin.filter(Char::isDigit)
                when {
                    digits.isEmpty() -> { Prefs.update { it.copy(pinHash = null) }; toast(ctx, "PIN lock off") }
                    digits.length < 4 -> toast(ctx, "PIN must be at least 4 digits")
                    else -> { Prefs.update { it.copy(pinHash = Prefs.hashPin(digits)) }; toast(ctx, "PIN set - you'll be asked for it when the app starts") }
                }
            }
        }
        if (portDialog) {
            InputDialog("Web share port", s.webPort.toString(), "1024-65535", numeric = true, onDismiss = { portDialog = false }) { v ->
                portDialog = false
                v.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { p -> Prefs.update { it.copy(webPort = p) } }
                    ?: toast(ctx, "Enter a number between 1024 and 65535")
            }
        }
    }
}

class WebShareScreen(initialRoot: String?) : Screen() {
    private var root by mutableStateOf(initialRoot)

    @Composable
    override fun Content() {
        val ctx = LocalContext.current
        val running by WebShare.running.collectAsState()
        val s by Prefs.flow.collectAsState()
        val roots = remember { StorageRoots.list(ctx).filter { it.path != "/" } }
        val chosen = root ?: running ?: roots.firstOrNull()?.path ?: "/sdcard"
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 56.dp, vertical = 28.dp)) {
            Text("Web share", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Open the address below in a browser on your phone or computer (same Wi-Fi) to browse, download and " +
                    "upload files to this TV. Anyone on your network can use it while it's on, so turn it off when you're done.",
                style = MaterialTheme.typography.bodyMedium, modifier = Modifier.alpha(0.75f).padding(vertical = 10.dp),
            )
            SectionTitle("Folder to share")
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val options = (roots.map { it.name to it.path } + listOfNotNull(root?.let { File(it).name to it })).distinctBy { it.second }
                options.forEach { (label, path) ->
                    TvButton(label, { root = path }, selected = chosen == path, enabled = running == null)
                }
            }
            Text(chosen, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 6.dp, top = 4.dp).alpha(0.7f))

            Row(Modifier.padding(top = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                if (running == null) {
                    TvButton("Start sharing", {
                        try {
                            WebShare.start(File(chosen), s.webPort)
                        } catch (e: Exception) {
                            toast(ctx, "Couldn't start: ${e.message}")
                        }
                    }, icon = Icons.Filled.PlayArrow, focusRequester = autoFocus())
                } else {
                    TvButton("Stop sharing", { WebShare.stop() }, icon = Icons.Filled.Stop, focusRequester = autoFocus())
                }
            }
            if (running != null) {
                SectionTitle("Open in your browser")
                val urls = WebShare.urls()
                if (urls.isEmpty()) Text("No network connection found.")
                urls.forEach {
                    Text(it, fontSize = 38.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                }
                Text("Sharing: $running", modifier = Modifier.padding(top = 8.dp).alpha(0.7f))
            }
        }
    }
}

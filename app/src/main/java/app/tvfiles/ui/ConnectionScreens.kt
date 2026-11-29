package app.tvfiles.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.tvfiles.data.Connection
import app.tvfiles.data.Connections
import app.tvfiles.data.CryptoBox
import app.tvfiles.data.Proto
import app.tvfiles.net.Discovery
import app.tvfiles.net.FoundHost
import app.tvfiles.util.friendlyError
import app.tvfiles.vfs.Vfs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ConnectionEditScreen(private val existing: Connection?, prefill: Connection? = null) : Screen() {
    private val init = existing ?: prefill ?: Connection()
    private var name by mutableStateOf(init.name)
    private var proto by mutableStateOf(init.proto)
    private var host by mutableStateOf(init.host)
    private var port by mutableStateOf(if (init.port > 0) init.port.toString() else "")
    private var path by mutableStateOf(init.path)
    private var user by mutableStateOf(init.username)
    private var password by mutableStateOf("")
    private var domain by mutableStateOf(init.domain)
    private var anonymous by mutableStateOf(init.anonymous)
    private var savePw by mutableStateOf(init.savePassword)
    private var keyPath by mutableStateOf(init.keyPath)
    private var trustAll by mutableStateOf(init.trustAllCerts)
    private var status by mutableStateOf<String?>(null)
    private var testing by mutableStateOf(false)
    private val hasSavedPw = existing?.passwordEnc != null

    private fun build(): Connection = init.copy(
        name = name.trim().ifBlank { host.trim() },
        proto = proto,
        host = host.trim().removePrefix("smb://").removePrefix("ftp://").removePrefix("sftp://")
            .removePrefix("http://").removePrefix("https://").trimEnd('/'),
        port = port.trim().toIntOrNull() ?: 0,
        path = path.trim(),
        username = user.trim(),
        domain = domain.trim(),
        anonymous = anonymous,
        savePassword = savePw,
        keyPath = keyPath.trim(),
        trustAllCerts = trustAll,
        passwordEnc = when {
            !savePw || anonymous -> null
            password.isNotEmpty() -> CryptoBox.encrypt(password)
            hasSavedPw -> existing!!.passwordEnc
            else -> CryptoBox.encrypt("")
        },
    )

    private fun effectivePassword(): String? = when {
        anonymous -> null
        password.isNotEmpty() -> password
        else -> existing?.password() ?: ""
    }

    @Composable
    private fun Field(
        label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier,
        secret: Boolean = false, number: Boolean = false, placeholder: String? = null,
    ) {
        TvTextField(
            value = value,
            onValueChange = onChange,
            label = label,
            placeholder = placeholder,
            singleLine = true,
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                keyboardType = when {
                    secret -> KeyboardType.Password
                    number -> KeyboardType.Number
                    else -> KeyboardType.Uri
                }
            ),
            modifier = modifier.padding(vertical = 4.dp),
        )
    }

    @Composable
    override fun Content() {
        val nav = LocalNav.current
        val scope = rememberCoroutineScope()
        var confirmDelete by remember { mutableStateOf(false) }

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 56.dp, vertical = 28.dp)) {
            Text(if (existing == null) "Add network server" else "Edit ${existing.name}", style = MaterialTheme.typography.headlineSmall)
            SectionTitle("Protocol")
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val first = autoFocus()
                Proto.entries.forEachIndexed { i, p ->
                    TvButton(
                        p.short, { proto = p }, icon = protoIcon(p), selected = proto == p,
                        focusRequester = if (i == 0) first else null,
                    )
                }
            }
            Text(proto.label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.7f).padding(start = 6.dp))

            SectionTitle("Server")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Field("Host name or IP address", host, { host = it }, Modifier.weight(2f), placeholder = "192.168.1.10 or nas.local")
                Field("Port", port, { port = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f), number = true, placeholder = "${proto.defaultPort}")
            }
            Field(
                when (proto) {
                    Proto.SMB -> "Share / folder (optional)"
                    Proto.WEBDAV, Proto.WEBDAVS -> "Path on server (e.g. /remote.php/dav/files/me)"
                    else -> "Start folder (optional)"
                },
                path, { path = it }, Modifier.fillMaxWidth(),
                placeholder = if (proto == Proto.SMB) "/Media  - leave empty to list all shares" else "/",
            )
            Field("Display name (optional)", name, { name = it }, Modifier.fillMaxWidth())

            SectionTitle("Login")
            ToggleRow(
                if (proto == Proto.SMB) "Guest / anonymous access" else "Anonymous login",
                anonymous,
            ) { anonymous = !anonymous }
            if (!anonymous) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Field("User name", user, { user = it }, Modifier.weight(1f))
                    Field(
                        if (proto == Proto.SFTP && keyPath.isNotBlank()) "Key passphrase" else "Password",
                        password, { password = it }, Modifier.weight(1f), secret = true,
                        placeholder = if (hasSavedPw) "•••••• (saved - leave empty to keep)" else null,
                    )
                }
                if (proto == Proto.SMB) Field("Domain / workgroup (optional)", domain, { domain = it }, Modifier.fillMaxWidth())
                if (proto == Proto.SFTP) Field("Private key file on this TV (optional)", keyPath, { keyPath = it }, Modifier.fillMaxWidth(), placeholder = "/storage/emulated/0/id_ed25519")
                ToggleRow("Save password", savePw, sub = "Encrypted with a key kept in the TV's secure hardware keystore. If off, you're asked on every connect.") { savePw = !savePw }
            }
            if (proto == Proto.FTPS || proto == Proto.WEBDAVS) {
                ToggleRow("Accept self-signed certificates", trustAll, sub = "Needed for most home NAS boxes. Only enable on your own network.") { trustAll = !trustAll }
            }

            Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                TvButton("Save", {
                    if (host.isBlank()) { status = "✗ Enter a host name or IP address"; return@TvButton }
                    val c = build()
                    Connections.save(c)
                    Vfs.invalidate(c.id)
                    nav.pop()
                }, icon = Icons.Filled.Save)
                TvButton(if (testing) "Testing…" else "Test connection", {
                    if (testing || host.isBlank()) return@TvButton
                    testing = true
                    status = null
                    scope.launch {
                        status = withContext(Dispatchers.IO) {
                            try {
                                val p = Vfs.create(build(), effectivePassword())
                                try {
                                    val root = p.rootPath()
                                    val n = p.list(root).size
                                    "✓ Connected - $n items in $root"
                                } finally {
                                    p.close()
                                }
                            } catch (e: Exception) {
                                "✗ " + friendlyError(e)
                            }
                        }
                        testing = false
                    }
                }, icon = Icons.Filled.NetworkCheck)
                if (existing != null) TvButton("Delete", { confirmDelete = true }, icon = Icons.Filled.Delete)
                TvButton("Cancel", { nav.pop() })
            }
            status?.let {
                Text(
                    it, style = MaterialTheme.typography.titleMedium,
                    color = if (it.startsWith("✓")) Color(0xFF80E0A0) else MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 14.dp),
                )
            }
            Spacer(Modifier.height(60.dp))
        }

        if (confirmDelete && existing != null) {
            ConfirmDialog("Delete server?", "Remove “${existing.name}” and its saved password?", "Delete", { confirmDelete = false }) {
                Vfs.invalidate(existing.id)
                Connections.delete(existing.id)
                nav.pop()
            }
        }
    }
}

class DiscoverScreen : Screen() {
    private var discovery: Discovery? = null

    @Composable
    override fun Content() {
        val nav = LocalNav.current
        val act = LocalMainActivity.current
        val d = remember { discovery ?: Discovery(act).also { discovery = it; it.start() } }
        val hosts by d.hosts.collectAsState()
        val scanning by d.scanning.collectAsState()
        var choose by remember { mutableStateOf<FoundHost?>(null) }
        DisposableEffect(Unit) { onDispose { if (!nav.stack.contains(this@DiscoverScreen)) d.stop() } }
        BackHandler { d.stop(); nav.pop() }

        Column(Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 28.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Servers on your network", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                if (scanning) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Scanning…")
                    Spacer(Modifier.width(16.dp))
                }
                TvButton("Rescan", { d.start() }, icon = Icons.Filled.Refresh, focusRequester = if (hosts.isEmpty()) autoFocus() else null)
                Spacer(Modifier.width(10.dp))
                TvButton("Add manually", { nav.push(ConnectionEditScreen(null)) }, icon = Icons.Filled.Add)
            }
            Text(
                "Looks for Windows/Samba (SMB), FTP, SFTP and WebDAV servers. Select one to set it up.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.7f).padding(vertical = 8.dp),
            )
            val list = hosts.values.sortedWith(compareBy({ it.name == null }, { it.address.split('.').lastOrNull()?.toIntOrNull() ?: 0 }))
            if (list.isEmpty() && !scanning) {
                Text("Nothing found. Check the server is on and on the same network.", Modifier.padding(top = 30.dp))
            }
            val first = autoFocus(list.isNotEmpty())
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(4.dp)) {
                items(list, key = { it.address }) { h ->
                    FocusBox(
                        onClick = {
                            if (h.services.size == 1) setup(nav, h, h.services.keys.first()) else choose = h
                        },
                        modifier = Modifier.fillMaxWidth().then(if (h == list.first()) Modifier.focusRequester(first) else Modifier),
                        scaleOnFocus = 1.01f,
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(protoIcon(h.services.keys.first()), null, Modifier.size(30.dp))
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                Text(h.name ?: h.address, style = MaterialTheme.typography.titleMedium)
                                if (h.name != null) Text(h.address, style = MaterialTheme.typography.bodySmall)
                            }
                            Text(h.services.keys.joinToString("  ") { it.short }, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }

        choose?.let { h ->
            MenuDialog(
                "Connect to ${h.name ?: h.address} using",
                h.services.map { (p, _) -> MenuItem(p.label, protoIcon(p)) { setup(nav, h, p) } },
            ) { choose = null }
        }
    }

    private fun setup(nav: Nav, h: FoundHost, p: Proto) {
        val port = h.services[p] ?: 0
        nav.push(
            ConnectionEditScreen(
                null,
                Connection(
                    name = h.name ?: h.address, proto = p, host = h.address,
                    port = if (port == p.defaultPort) 0 else port,
                ),
            )
        )
    }
}

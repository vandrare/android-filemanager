package app.tvfiles.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.tvfiles.data.Prefs
import app.tvfiles.util.Perms

/** A screen in the app's back stack. Each instance keeps its own state while covered by other screens. */
abstract class Screen {
    @Composable
    abstract fun Content()
}

class Nav {
    val stack = mutableStateListOf<Screen>()
    fun push(s: Screen) { stack.add(s) }
    fun pop() { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
}

val LocalNav = staticCompositionLocalOf<Nav> { error("Nav not provided") }
val LocalMainActivity = staticCompositionLocalOf<MainActivity> { error("Activity not provided") }

private val AppColors = darkColorScheme(
    primary = Color(0xFF7AB8FF),
    onPrimary = Color(0xFF00213F),
    secondary = Color(0xFFB4C7E7),
    secondaryContainer = Color(0xFF2B3A52),
    onSecondaryContainer = Color(0xFFDCE6F7),
    background = Color(0xFF0F1115),
    onBackground = Color(0xFFE6E8EE),
    surface = Color(0xFF181B21),
    onSurface = Color(0xFFE6E8EE),
    surfaceVariant = Color(0xFF232731),
    onSurfaceVariant = Color(0xFFA7AEBD),
    error = Color(0xFFFF8A80),
)

@Composable
fun AppTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = AppColors, content = content)

class MainActivity : ComponentActivity() {
    val storageGranted = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        storageGranted.value = Perms.hasStorage(this)
        setContent { AppTheme { Root(this) } }
    }

    /** Treat Esc on a keyboard (or the emulator) like the remote's Back button. */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == android.view.KeyEvent.ACTION_UP) onBackPressedDispatcher.onBackPressed()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        storageGranted.value = Perms.hasStorage(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        storageGranted.value = Perms.hasStorage(this)
    }
}

@Composable
private fun Root(act: MainActivity) {
    val nav = remember { Nav().apply { push(HomeScreen()) } }
    var unlocked by remember { mutableStateOf(Prefs.current.pinHash == null) }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (!unlocked) {
            PinLock { unlocked = true }
        } else {
            CompositionLocalProvider(LocalNav provides nav, LocalMainActivity provides act) {
                BackHandler(enabled = nav.stack.size > 1) { nav.pop() }
                val top = nav.stack.last()
                key(top) { top.Content() }
            }
        }
    }
}

@Composable
private fun PinLock(onUnlock: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    fun check() {
        if (Prefs.hashPin(pin) == Prefs.current.pinHash) onUnlock() else { wrong = true; pin = "" }
    }
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.Lock, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Text("Enter PIN to unlock", style = MaterialTheme.typography.headlineSmall)
        TvTextField(
            value = pin,
            onValueChange = { pin = it.filter(Char::isDigit).take(12); wrong = false },
            singleLine = true,
            isError = wrong,
            label = if (wrong) "Wrong PIN" else "PIN",
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { check() }),
            modifier = Modifier.width(280.dp).focusRequester(autoFocus()),
        )
        TvButton("Unlock", { check() }, icon = Icons.Filled.Lock)
    }
}

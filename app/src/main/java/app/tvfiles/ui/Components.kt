package app.tvfiles.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Click handling that works with a TV remote: OK = click, holding OK or pressing MENU = long click.
 * Touch and mouse still work through combinedClickable.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.tvClickable(enabled: Boolean = true, onLongClick: (() -> Unit)? = null, onClick: () -> Unit): Modifier = composed {
    val st = remember { BooleanArray(2) } // [0] = saw key down here, [1] = long press already fired
    val click by rememberUpdatedState(onClick)
    val longClick by rememberUpdatedState(onLongClick)
    this
        .onPreviewKeyEvent { ev ->
            if (!enabled) return@onPreviewKeyEvent false
            val select = ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter
            when {
                select && ev.type == KeyEventType.KeyDown -> {
                    if (ev.nativeKeyEvent.repeatCount == 0) {
                        st[0] = true; st[1] = false
                    } else if (st[0] && !st[1] && longClick != null) {
                        st[1] = true
                        longClick?.invoke()
                    }
                    true
                }
                select && ev.type == KeyEventType.KeyUp -> {
                    val fire = st[0] && !st[1]
                    st[0] = false; st[1] = false
                    if (fire) click()
                    true
                }
                ev.key == Key.Menu && ev.type == KeyEventType.KeyUp && longClick != null -> {
                    longClick?.invoke(); true
                }
                else -> false
            }
        }
        .combinedClickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            enabled = enabled,
            onLongClick = onLongClick,
            onClick = onClick,
        )
}

/** A focusable surface that lights up and grows slightly when focused by the remote. */
@Composable
fun FocusBox(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    shape: Shape = RoundedCornerShape(12.dp),
    idleColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    enabled: Boolean = true,
    selected: Boolean = false,
    scaleOnFocus: Float = 1.04f,
    onFocus: (() -> Unit)? = null,
    content: @Composable BoxScope.(focused: Boolean) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (focused) scaleOnFocus else 1f, label = "focusScale")
    val cs = MaterialTheme.colorScheme
    val bg = when {
        focused -> cs.primary
        selected -> cs.secondaryContainer
        else -> idleColor
    }
    val fg = when {
        focused -> cs.onPrimary
        selected -> cs.onSecondaryContainer
        else -> cs.onSurface
    }
    Box(
        modifier
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .focusProperties { canFocus = enabled }
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocus?.invoke()
            }
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(shape)
            .background(bg)
            .then(if (focused) Modifier.border(2.dp, cs.onPrimary.copy(alpha = 0.5f), shape) else Modifier)
            .alpha(if (enabled) 1f else 0.45f)
            .tvClickable(enabled, onLongClick, onClick)
    ) {
        CompositionLocalProvider(LocalContentColor provides fg) { content(focused) }
    }
}

@Composable
fun TvButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    selected: Boolean = false,
    focusRequester: FocusRequester? = null,
    onLongClick: (() -> Unit)? = null,
) {
    FocusBox(
        onClick = onClick, modifier = modifier, onLongClick = onLongClick, focusRequester = focusRequester,
        shape = RoundedCornerShape(50), enabled = enabled, selected = selected, scaleOnFocus = 1.06f,
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, null, Modifier.size(20.dp))
                if (text.isNotEmpty()) Spacer(Modifier.width(8.dp))
            }
            if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

@Composable
fun ToggleRow(label: String, checked: Boolean, modifier: Modifier = Modifier, sub: String? = null, onToggle: () -> Unit) {
    FocusBox(onClick = onToggle, modifier = modifier.fillMaxWidth(), idleColor = Color.Transparent, scaleOnFocus = 1.01f) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (checked) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank, null)
            Spacer(Modifier.width(14.dp))
            Column {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.75f))
            }
        }
    }
}

/** A row with a label on the left and a value on the right; clicking cycles / edits the value. */
@Composable
fun ValueRow(label: String, value: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    FocusBox(onClick = onClick, modifier = modifier.fillMaxWidth(), idleColor = Color.Transparent, scaleOnFocus = 1.01f) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Remembers a FocusRequester and focuses it shortly after first composition. */
@Composable
fun autoFocus(key: Any? = Unit): FocusRequester {
    val fr = remember { FocusRequester() }
    LaunchedEffect(key) {
        delay(60)
        runCatching { fr.requestFocus() }
    }
    return fr
}

@Composable
fun TvDialog(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier.widthIn(min = 420.dp, max = 680.dp).padding(24.dp),
        ) {
            Column(Modifier.padding(24.dp).verticalScroll(rememberScrollState())) {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.size(16.dp))
                content()
            }
        }
    }
}

data class MenuItem(val label: String, val icon: ImageVector, val action: () -> Unit)

@Composable
fun MenuDialog(title: String, items: List<MenuItem>, onDismiss: () -> Unit) {
    TvDialog(title, onDismiss) {
        val fr = autoFocus()
        items.forEachIndexed { i, item ->
            FocusBox(
                onClick = { onDismiss(); item.action() },
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                focusRequester = if (i == 0) fr else null,
                idleColor = Color.Transparent,
                scaleOnFocus = 1.02f,
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(item.icon, null, Modifier.size(22.dp))
                    Spacer(Modifier.width(16.dp))
                    Text(item.label, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

@Composable
fun ConfirmDialog(title: String, message: String, confirm: String = "OK", onDismiss: () -> Unit, onConfirm: () -> Unit) {
    TvDialog(title, onDismiss) {
        Text(message, style = MaterialTheme.typography.bodyLarge)
        Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TvButton(confirm, { onDismiss(); onConfirm() }, focusRequester = autoFocus())
            TvButton("Cancel", onDismiss)
        }
    }
}

@Composable
fun InputDialog(
    title: String,
    initial: String = "",
    label: String = "",
    password: Boolean = false,
    numeric: Boolean = false,
    selectBaseName: Boolean = false,
    confirm: String = "OK",
    extra: (@Composable ColumnScope.() -> Unit)? = null,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val selEnd = if (selectBaseName && initial.lastIndexOf('.') > 0) initial.lastIndexOf('.') else initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, selEnd))) }
    TvDialog(title, onDismiss) {
        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            label = { Text(label) },
            singleLine = true,
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                keyboardType = when {
                    numeric && password -> KeyboardType.NumberPassword
                    numeric -> KeyboardType.Number
                    password -> KeyboardType.Password
                    else -> KeyboardType.Text
                },
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onConfirm(value.text) }),
            modifier = Modifier.fillMaxWidth().focusRequester(autoFocus()).dpadEscape(true, keyboardOnFocus = true) { value },
        )
        extra?.invoke(this)
        Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TvButton(confirm, { onConfirm(value.text) })
            TvButton("Cancel", onDismiss)
        }
    }
}

@Composable
fun BusyDialog(text: String, onCancel: () -> Unit) {
    TvDialog("Please wait", onCancel) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(28.dp))
            Spacer(Modifier.width(16.dp))
            Text(text, style = MaterialTheme.typography.bodyLarge)
        }
        TvButton("Cancel", onCancel, Modifier.padding(top = 20.dp), focusRequester = autoFocus())
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(top = 22.dp, bottom = 8.dp),
    )
}

/**
 * Lets the remote's D-pad leave a text field: Up/Down always move focus (or only from the first/last
 * line when multi-line), Left/Right move focus when the cursor is already at that edge.
 */
fun Modifier.dpadEscape(
    singleLine: Boolean,
    keyboardOnFocus: Boolean = false,
    current: () -> TextFieldValue,
): Modifier = composed {
    val fm = LocalFocusManager.current
    val kb = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    onFocusChanged {
        // On a TV the keyboard should open only when OK is pressed, not whenever focus passes over a field.
        if (it.isFocused && !keyboardOnFocus) scope.launch { delay(30); kb?.hide() }
    }.onPreviewKeyEvent { ev ->
        val select = ev.key == Key.DirectionCenter || ev.key == Key.Enter || ev.key == Key.NumPadEnter
        if (select && ev.type == KeyEventType.KeyUp) { kb?.show(); return@onPreviewKeyEvent true }
        if (select) return@onPreviewKeyEvent true
        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        val v = current()
        val t = v.text
        val sel = v.selection
        val dir = when (ev.key) {
            Key.DirectionUp -> if (singleLine || !t.substring(0, sel.min).contains('\n')) FocusDirection.Up else null
            Key.DirectionDown -> if (singleLine || !t.substring(sel.max).contains('\n')) FocusDirection.Down else null
            Key.DirectionLeft -> if (sel.min == 0) FocusDirection.Left else null
            Key.DirectionRight -> if (sel.max >= t.length) FocusDirection.Right else null
            else -> null
        } ?: return@onPreviewKeyEvent false
        fm.moveFocus(dir)
        true
    }
}

/** OutlinedTextField with a String value that the remote's D-pad can navigate out of. */
@Composable
fun TvTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    singleLine: Boolean = true,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    textStyle: TextStyle = LocalTextStyle.current,
) {
    var tfv by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    if (tfv.text != value) tfv = TextFieldValue(value, TextRange(value.length))
    OutlinedTextField(
        value = tfv,
        onValueChange = {
            tfv = it
            if (it.text != value) onValueChange(it.text)
        },
        label = label?.let { { Text(it) } },
        placeholder = placeholder?.let { { Text(it) } },
        singleLine = singleLine,
        isError = isError,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        textStyle = textStyle,
        modifier = modifier.dpadEscape(singleLine) { tfv },
    )
}

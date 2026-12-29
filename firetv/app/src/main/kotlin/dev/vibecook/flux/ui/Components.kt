package dev.vibecook.flux.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text

/** Focus lifts a control toward the light and rings it in white, as in the web client. */
@Composable
fun FocusSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp),
    color: Color = Palette.panel,
    contentColor: Color = Palette.text,
    focusedScale: Float = 1.06f,
    enabled: Boolean = true,
    role: Role = Role.Button,
    content: @Composable BoxScope.() -> Unit,
) = Surface(
    onClick = onClick,
    modifier = modifier.semantics { this.role = role },
    enabled = enabled,
    shape = ClickableSurfaceDefaults.shape(shape),
    colors = ClickableSurfaceDefaults.colors(
        containerColor = color, contentColor = contentColor,
        focusedContainerColor = color, focusedContentColor = contentColor,
        pressedContainerColor = color, pressedContentColor = contentColor,
        disabledContainerColor = color.copy(alpha = 0.4f), disabledContentColor = contentColor.copy(alpha = 0.45f),
    ),
    scale = ClickableSurfaceDefaults.scale(focusedScale = focusedScale),
    border = ClickableSurfaceDefaults.border(
        focusedBorder = Border(BorderStroke(2.dp, Palette.focus), inset = 3.dp, shape = shape),
    ),
    content = content,
)

@Composable
fun FluxButton(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    primary: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    FocusSurface(
        onClick, modifier, CircleShape,
        color = if (primary) Palette.text else Palette.panelHigh,
        contentColor = if (primary) Palette.textDark else Palette.text,
        enabled = enabled,
    ) {
        Row(
            Modifier.heightIn(min = 40.dp).padding(horizontal = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) Icon(icon, contentDescription = null, Modifier.size(18.dp))
            Text(label, style = Type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Shows its text until Center turns it into a real text field. Fire TV's
 * keyboard covers most of the screen, so passing by must not open it.
 */
@Composable
fun FluxTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Done,
    onDone: () -> Unit = {},
) {
    var editing by remember { mutableStateOf(false) }
    val surface = remember { FocusRequester() }
    Box {
        FocusSurface(
            { editing = true }, modifier.focusRequester(surface).semantics { contentDescription = "$label. $value" }, focusedScale = 1f,
        ) {
            Text(
                value.ifEmpty { label }, FIELD_PADDING,
                color = if (value.isEmpty()) Palette.textDim else Palette.text, style = Type.heading,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (editing) {
            // The focus has to leave the field before the field does.
            Editor(value, onValueChange, label, keyboardType, imeAction, Modifier.matchParentSize(), onLeave = { editing = false }) {
                surface.requestFocus()
                onDone()
            }
        }
    }
}

@Composable
private fun Editor(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    keyboardType: KeyboardType,
    imeAction: ImeAction,
    modifier: Modifier,
    onLeave: () -> Unit,
    onDone: () -> Unit,
) {
    val state = rememberTextFieldState(value)
    val requester = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val changed by rememberUpdatedState(onValueChange)
    LaunchedEffect(Unit) {
        requester.requestFocus()
        snapshotFlow { state.text.toString() }.collect { changed(it) }
    }
    BasicTextField(
        state,
        modifier.focusRequester(requester).semantics { contentDescription = label }.onFocusChanged {
            if (focused && !it.isFocused) onLeave()
            focused = it.isFocused
        },
        textStyle = Type.heading.copy(color = Palette.text),
        lineLimits = TextFieldLineLimits.SingleLine,
        cursorBrush = SolidColor(Palette.focus),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = keyboardType, imeAction = imeAction),
        onKeyboardAction = {
            changed(state.text.toString())
            onDone()
        },
        decorator = { field ->
            Box(
                Modifier.background(Palette.panelRaised, RoundedCornerShape(12.dp))
                    .border(2.dp, Palette.focus, RoundedCornerShape(12.dp)).then(FIELD_PADDING),
            ) { field() }
        },
    )
}

private val FIELD_PADDING = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)

@Composable
fun Heading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.semantics { heading() }, style = Type.heading, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/** A short fact over artwork. */
@Composable
fun Tag(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.background(Palette.canvas.copy(alpha = 0.8f), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
        style = Type.caption, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/** One line of a [ChoiceDialog]. */
class Choice<out T>(val value: T, val title: String, val note: String? = null)

/**
 * A list at the right edge, over the page. It is a window of its own, so the
 * focus can't leave it and Back closes it.
 */
@Composable
fun <T> ChoiceDialog(title: String, choices: List<Choice<T>>, selected: T, onDismiss: () -> Unit, onChoose: (T) -> Unit) {
    val current = choices.indexOfFirst { it.value == selected }.coerceAtLeast(0)
    val list = rememberLazyListState(initialFirstVisibleItemIndex = current)
    val requester = remember { FocusRequester() }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), Alignment.CenterEnd) {
            Column(Modifier.fillMaxHeight().width(380.dp).background(Palette.panel).padding(top = Overscan.vertical)) {
                Heading(title, Modifier.padding(horizontal = 28.dp, vertical = 12.dp))
                LazyColumn(
                    state = list,
                    contentPadding = PaddingValues(start = 20.dp, end = 32.dp, bottom = Overscan.vertical),
                ) {
                    items(choices.size) { index ->
                        val choice = choices[index]
                        ChoiceRow(
                            choice, selected = index == current,
                            if (index == current) Modifier.focusRequester(requester) else Modifier,
                        ) {
                            onDismiss()
                            onChoose(choice.value)
                        }
                    }
                }
            }
        }
        LaunchedEffect(Unit) { requester.requestFocus() }
    }
}

@Composable
private fun ChoiceRow(choice: Choice<*>, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    FocusSurface(
        onClick,
        modifier.fillMaxWidth().padding(vertical = 4.dp).semantics { this.selected = selected },
        focusedScale = 1f, role = Role.RadioButton,
    ) {
        Row(
            Modifier.heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(18.dp)) { if (selected) Icon(Icons.check, contentDescription = null) }
            Column {
                Text(choice.title, style = Type.label)
                if (choice.note != null) Text(choice.note, color = Palette.textDim, style = Type.caption)
            }
        }
    }
}

/** Asks before something that can't be undone from here. The focus starts on the way out. */
@Composable
fun ConfirmDialog(title: String, paragraphs: List<String>, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val requester = remember { FocusRequester() }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            Column(
                Modifier.widthIn(max = 560.dp).background(Palette.panel, RoundedCornerShape(20.dp)).padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(title, Modifier.semantics { heading() }, style = Type.title)
                for (paragraph in paragraphs) Text(paragraph, color = Palette.textDim)
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FluxButton("Cancel", Modifier.focusRequester(requester), onClick = onDismiss)
                    FluxButton(action, primary = true, onClick = onConfirm)
                }
            }
        }
        LaunchedEffect(Unit) { requester.requestFocus() }
    }
}

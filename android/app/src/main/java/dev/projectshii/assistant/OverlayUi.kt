package dev.projectshii.assistant

import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** One shared Compose lifecycle owner for all overlay ComposeViews. */
class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    init {
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    fun destroy() {
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        store.clear()
    }
}

fun createOverlayComposeView(
    context: Context,
    owner: OverlayLifecycleOwner,
    content: @Composable () -> Unit
): ComposeView {
    val view = ComposeView(context)
    view.setViewTreeLifecycleOwner(owner)
    view.setViewTreeSavedStateRegistryOwner(owner)
    view.setViewTreeViewModelStoreOwner(owner)
    view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
    view.setContent(content)
    return view
}

class OverlayUiState {
    var progress by mutableStateOf(-1)
    var opacity by mutableStateOf(0.92f)
    var menuOpen by mutableStateOf(false)
    var panelOpen by mutableStateOf(false)
    var dismissArmed by mutableStateOf(false)
    var draft by mutableStateOf("")
    var status by mutableStateOf("Siap")
    var reply by mutableStateOf("")
    var busy by mutableStateOf(false)
    var recording by mutableStateOf(false)
    var keyboardTick by mutableIntStateOf(0)
    var imageAttached by mutableStateOf(false)
}

data class OverlayActions(
    val onVoice: () -> Unit,
    val onSearchScreen: () -> Unit,
    val onCloseMenu: () -> Unit,
    val onKeyboard: () -> Unit,
    val onMenuDragBy: (Float) -> Unit,
    val onMenuDragEnd: () -> Unit,
    val onPanelClose: () -> Unit,
    val onPanelSend: () -> Unit,
    val onPanelVoice: () -> Unit,
    val onDraftChange: (String) -> Unit
)

@Composable
fun FloatingMenu(
    ui: OverlayUiState,
    actions: OverlayActions,
    slideFromBottom: Boolean
) {
    val density = LocalDensity.current
    val distancePx = with(density) { 120.dp.toPx() }
    val offset = remember { Animatable(if (slideFromBottom) -distancePx else distancePx) }
    LaunchedEffect(Unit) {
        offset.animateTo(0f, spring(dampingRatio = 0.78f, stiffness = 520f))
    }

    ShiiTheme {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(ui.opacity)
                .graphicsLayer { translationY = offset.value }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDrag = { change, dragAmount ->
                            change.consume()
                            actions.onMenuDragBy(dragAmount.y)
                        },
                        onDragEnd = { actions.onMenuDragEnd() },
                        onDragCancel = { actions.onMenuDragEnd() }
                    )
                },
            cornerRadius = 32.dp,
            insideMargin = PaddingValues(6.dp),
            colors = CardDefaults.defaultColors(
                color = MiuixTheme.colorScheme.surface.copy(alpha = 0.94f)
            )
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                MenuOption(
                    background = MiuixTheme.colorScheme.primary,
                    tint = MiuixTheme.colorScheme.onPrimary,
                    contentDescription = "Bicara ke Shii",
                    onClick = actions.onVoice,
                    onDragBy = actions.onMenuDragBy,
                    onDragEnd = actions.onMenuDragEnd
                ) { color -> SpeakingIcon(color) }
                MenuOption(
                    background = MiuixTheme.colorScheme.surfaceVariant,
                    tint = MiuixTheme.colorScheme.onBackground,
                    contentDescription = "Cari di layar",
                    onClick = actions.onSearchScreen,
                    onDragBy = actions.onMenuDragBy,
                    onDragEnd = actions.onMenuDragEnd
                ) { color -> SearchScreenIcon(color) }
                MenuOption(
                    background = MiuixTheme.colorScheme.surfaceVariant,
                    tint = MiuixTheme.colorScheme.onBackground,
                    contentDescription = "Matikan mata Shii",
                    onClick = actions.onCloseMenu,
                    onDragBy = actions.onMenuDragBy,
                    onDragEnd = actions.onMenuDragEnd
                ) { color -> CloseIcon(color) }
                MenuOption(
                    background = MiuixTheme.colorScheme.surfaceVariant,
                    tint = MiuixTheme.colorScheme.onBackground,
                    contentDescription = "Ketik ke Shii",
                    onClick = actions.onKeyboard,
                    onDragBy = actions.onMenuDragBy,
                    onDragEnd = actions.onMenuDragEnd
                ) { color -> KeyboardIcon(color) }
            }
        }
    }
}

@Composable
private fun MenuOption(
    background: Color,
    tint: Color,
    contentDescription: String,
    onClick: () -> Unit,
    onDragBy: (Float) -> Unit,
    onDragEnd: () -> Unit,
    content: @Composable (Color) -> Unit
) {
    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(background)
            .border(1.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.35f), CircleShape)
            .pointerInput(Unit) {
                // Dragging may start on a button (child clickable consumes the
                // down event), so every option also forwards vertical drags to
                // the menu window.
                detectDragGestures(
                    onDrag = { change, dragAmount ->
                        change.consume()
                        onDragBy(dragAmount.y)
                    },
                    onDragEnd = { onDragEnd() },
                    onDragCancel = { onDragEnd() }
                )
            }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        content(tint)
    }
}

@Composable
fun DismissTarget(ui: OverlayUiState) {
    ShiiTheme {
        Card(
            modifier = Modifier
                .fillMaxSize()
                .alpha(1f),
            cornerRadius = 32.dp,
            insideMargin = PaddingValues(8.dp),
            colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surface)
        ) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CloseIcon(MiuixTheme.colorScheme.primary, Modifier.size(30.dp))
            }
        }
    }
}

@Composable
fun FloatingPanel(
    ui: OverlayUiState,
    actions: OverlayActions
) {
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(ui.keyboardTick) {
        if (ui.keyboardTick > 0) {
            delay(120)
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }

    ShiiTheme {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .alpha(ui.opacity),
            cornerRadius = 26.dp,
            insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surface.copy(alpha = 0.97f))
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Shii",
                            style = MiuixTheme.textStyles.title2,
                            color = MiuixTheme.colorScheme.primary
                        )
                        Text(
                            text = "System Handling Interpretation Interface",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onBackgroundVariant
                        )
                    }
                    TextButton(text = "Tutup", onClick = actions.onPanelClose)
                }

                Text(
                    text = ui.status,
                    style = MiuixTheme.textStyles.body2,
                    color = if (ui.busy) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackgroundVariant
                )

                if (ui.imageAttached) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(MiuixTheme.colorScheme.primary)
                        )
                        Text(
                            text = "Gambar layar terlampir",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.primary
                        )
                    }
                }

                if (ui.reply.isNotBlank()) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 190.dp),
                        cornerRadius = 16.dp,
                        insideMargin = PaddingValues(12.dp),
                        colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surfaceVariant)
                    ) {
                        Text(
                            text = ui.reply,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onBackground,
                            modifier = Modifier.verticalScroll(rememberScrollState())
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextField(
                        value = ui.draft,
                        onValueChange = actions.onDraftChange,
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester),
                        label = "Tanya Shii...",
                        useLabelAsPlaceholder = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { actions.onPanelSend() })
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = actions.onPanelSend,
                        enabled = !ui.busy && ui.draft.isNotBlank(),
                        colors = ButtonDefaults.buttonColorsPrimary()
                    ) {
                        Text("Kirim")
                    }
                }

                Button(
                    onClick = actions.onPanelVoice,
                    enabled = !ui.busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (ui.recording) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors()
                ) {
                    Text(if (ui.recording) "Berhenti & Kirim" else "Bicara ke Shii")
                }
            }
        }
    }
}

@Composable
private fun SpeakingIcon(color: Color) {
    Canvas(Modifier.size(28.dp)) {
        val w = size.width
        val h = size.height
        drawCircle(color = color, radius = w * 0.11f, center = Offset(w * 0.36f, h * 0.34f))
        drawArc(
            color = color,
            startAngle = 200f,
            sweepAngle = 140f,
            useCenter = false,
            topLeft = Offset(w * 0.17f, h * 0.44f),
            size = Size(w * 0.38f, h * 0.34f),
            style = Stroke(width = w * 0.075f, cap = StrokeCap.Round)
        )
        drawArc(
            color = color,
            startAngle = -52f,
            sweepAngle = 104f,
            useCenter = false,
            topLeft = Offset(w * 0.50f, h * 0.25f),
            size = Size(w * 0.22f, h * 0.42f),
            style = Stroke(width = w * 0.065f, cap = StrokeCap.Round)
        )
        drawArc(
            color = color,
            startAngle = -52f,
            sweepAngle = 104f,
            useCenter = false,
            topLeft = Offset(w * 0.64f, h * 0.17f),
            size = Size(w * 0.26f, h * 0.58f),
            style = Stroke(width = w * 0.065f, cap = StrokeCap.Round)
        )
    }
}

@Composable
private fun SearchScreenIcon(color: Color) {
    Canvas(Modifier.size(28.dp)) {
        val w = size.width
        val h = size.height
        val stroke = w * 0.075f
        // corner brackets
        val c = w * 0.16f
        val l = w * 0.13f
        drawLine(color, Offset(c, c + l), Offset(c, c), stroke, StrokeCap.Round)
        drawLine(color, Offset(c, c), Offset(c + l, c), stroke, StrokeCap.Round)
        drawLine(color, Offset(w - c - l, c), Offset(w - c, c), stroke, StrokeCap.Round)
        drawLine(color, Offset(w - c, c), Offset(w - c, c + l), stroke, StrokeCap.Round)
        drawLine(color, Offset(c, h - c - l), Offset(c, h - c), stroke, StrokeCap.Round)
        drawLine(color, Offset(c, h - c), Offset(c + l, h - c), stroke, StrokeCap.Round)
        drawLine(color, Offset(w - c - l, h - c), Offset(w - c, h - c), stroke, StrokeCap.Round)
        drawLine(color, Offset(w - c, h - c), Offset(w - c, h - c - l), stroke, StrokeCap.Round)
        // magnifier
        drawCircle(
            color = color,
            radius = w * 0.15f,
            center = Offset(w * 0.44f, h * 0.44f),
            style = Stroke(width = stroke)
        )
        drawLine(
            color,
            Offset(w * 0.55f, h * 0.55f),
            Offset(w * 0.70f, h * 0.70f),
            stroke,
            StrokeCap.Round
        )
    }
}

@Composable
private fun CloseIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        val stroke = w * 0.10f
        drawLine(color, Offset(w * 0.25f, h * 0.25f), Offset(w * 0.75f, h * 0.75f), stroke, StrokeCap.Round)
        drawLine(color, Offset(w * 0.75f, h * 0.25f), Offset(w * 0.25f, h * 0.75f), stroke, StrokeCap.Round)
    }
}

@Composable
private fun KeyboardIcon(color: Color) {
    Canvas(Modifier.size(28.dp)) {
        val w = size.width
        val h = size.height
        val stroke = w * 0.065f
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.10f, h * 0.27f),
            size = Size(w * 0.80f, h * 0.48f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.12f, w * 0.12f),
            style = Stroke(width = stroke)
        )
        val keyY = h * 0.41f
        for (i in 0..3) {
            drawCircle(color, radius = w * 0.032f, center = Offset(w * (0.24f + i * 0.15f), keyY))
        }
        drawLine(color, Offset(w * 0.28f, h * 0.62f), Offset(w * 0.72f, h * 0.62f), stroke, StrokeCap.Round)
    }
}

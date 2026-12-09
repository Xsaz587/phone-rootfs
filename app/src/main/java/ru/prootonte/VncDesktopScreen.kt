package ru.prootonte

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.shape.RoundedCornerShape
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun VncDesktopScreen(
    password: String,
    scalePercent: Int = 100,
    controlMode: String = RemoteVncView.CONTROL_TOUCHPAD,
    cursorSpeedPercent: Int = 100,
    invertScroll: Boolean = false,
    onInputSettingsChange: (String, Int, Boolean) -> Unit = { _, _, _ -> },
    onExit: () -> Unit,
    onStopDesktop: suspend () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val display = remember(context, scalePercent) { RemoteVncView(context, scalePercent) }
    val client = remember(display, password) { VncClient(display, password) }
    val connectionStatus by client.status.collectAsState()
    val frameWarning by client.frameWarning.collectAsState()
    var activeMode by remember(controlMode) { mutableStateOf(controlMode) }
    var speed by remember(cursorSpeedPercent) { mutableIntStateOf(cursorSpeedPercent) }
    var scrollInverted by remember(invertScroll) { mutableStateOf(invertScroll) }
    var showSettings by remember { mutableStateOf(false) }
    var showKeyPanel by remember { mutableStateOf(false) }
    var showKeyboard by remember { mutableStateOf(false) }
    var controlsExpanded by remember { mutableStateOf(false) }
    var keyboardText by remember { mutableStateOf("") }
    val density = LocalDensity.current
    var controlPanelOffset by remember(density) {
        mutableStateOf(with(density) { IntOffset(12.dp.roundToPx(), 12.dp.roundToPx()) })
    }
    var controlPanelSize by remember { mutableStateOf(IntSize.Zero) }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val stickyModifiers = remember { mutableStateListOf<Int>() }

    fun updateInputSettings(mode: String = activeMode, speedPercent: Int = speed, invert: Boolean = scrollInverted) {
        activeMode = mode
        speed = speedPercent.coerceIn(25, 300)
        scrollInverted = invert
        display.setInputSettings(activeMode, speed, scrollInverted)
        onInputSettingsChange(activeMode, speed, scrollInverted)
    }

    fun toggleModifier(keysym: Int) {
        if (keysym in stickyModifiers) {
            stickyModifiers.remove(keysym)
            client.sendKeyEvent(keysym, false)
        } else {
            stickyModifiers.add(keysym)
            client.sendKeyEvent(keysym, true)
        }
        display.requestFocus()
    }

    fun sendSoftText() {
        keyboardText.codePoints().forEach { codePoint ->
            val keysym = when (codePoint) {
                0x0a, 0x0d -> RemoteVncView.KEYSYM_RETURN
                0x09 -> RemoteVncView.KEYSYM_TAB
                0x08 -> RemoteVncView.KEYSYM_BACKSPACE
                else -> if (codePoint <= 0xff) codePoint else codePoint or 0x01000000
            }
            display.sendKeyPress(keysym)
        }
        keyboardText = ""
    }

    BackHandler(onBack = onExit)

    DisposableEffect(context) {
        val activity = context as? Activity
        val previousOrientation = activity?.requestedOrientation
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        onDispose {
            if (activity != null && previousOrientation != null) {
                activity.requestedOrientation = previousOrientation
            }
        }
    }

    DisposableEffect(context) {
        val window = (context as? Activity)?.window
        val controller = window?.let { WindowInsetsControllerCompat(it, it.decorView) }
        if (window != null) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            controller?.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (window != null) WindowCompat.setDecorFitsSystemWindows(window, true)
        }
    }

    DisposableEffect(client, display) {
        display.onPointerEvent = client::sendPointerEvent
        display.onKeyEvent = client::sendKeyEvent
        display.setInputSettings(activeMode, speed, scrollInverted)
        onDispose {
            stickyModifiers.toList().forEach { client.sendKeyEvent(it, false) }
            stickyModifiers.clear()
            display.onPointerEvent = null
            display.onKeyEvent = null
            client.close()
        }
    }

    LaunchedEffect(activeMode, speed, scrollInverted) {
        display.setInputSettings(activeMode, speed, scrollInverted)
    }
    LaunchedEffect(showKeyboard) {
        if (showKeyboard) {
            focusRequester.requestFocus()
            keyboardController?.show()
        } else {
            keyboardController?.hide()
            display.requestFocus()
        }
    }

    LaunchedEffect(client) {
        display.requestFocus()
        client.connectAndReconnect()
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val availableWidthPx = with(density) { maxWidth.roundToPx() }
        val availableHeightPx = with(density) { maxHeight.roundToPx() }
        val panelMaxWidth = maxWidth - 24.dp
        val dragHandleModifier = Modifier.pointerInput(
            availableWidthPx,
            availableHeightPx,
            controlPanelSize,
        ) {
            detectDragGestures { change, dragAmount ->
                change.consume()
                controlPanelOffset = IntOffset(
                    (controlPanelOffset.x + dragAmount.x.roundToInt())
                        .coerceIn(0, (availableWidthPx - controlPanelSize.width).coerceAtLeast(0)),
                    (controlPanelOffset.y + dragAmount.y.roundToInt())
                        .coerceIn(0, (availableHeightPx - controlPanelSize.height).coerceAtLeast(0)),
                )
            }
        }
        AndroidView(
            factory = { display },
            modifier = Modifier.fillMaxSize(),
        )
        frameWarning?.let { warning ->
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(16.dp),
                color = Color(0xE6B3261E),
                contentColor = Color.White,
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(warning, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
            }
        }
        Box(
            modifier = Modifier
                .offset { controlPanelOffset }
                .widthIn(max = panelMaxWidth)
                .onSizeChanged { size ->
                    controlPanelSize = size
                    controlPanelOffset = IntOffset(
                        controlPanelOffset.x.coerceIn(
                            0,
                            (availableWidthPx - size.width).coerceAtLeast(0),
                        ),
                        controlPanelOffset.y.coerceIn(
                            0,
                            (availableHeightPx - size.height).coerceAtLeast(0),
                        ),
                    )
                },
        ) {
            AnimatedContent(
                targetState = controlsExpanded,
                transitionSpec = {
                    (fadeIn() + scaleIn(initialScale = 0.88f)) togetherWith
                        (fadeOut() + scaleOut(targetScale = 0.88f))
                },
                label = "floating-desktop-controls",
            ) { expanded ->
                Surface(
                    color = Color(0xE626282D),
                    contentColor = Color.White,
                    shape = RoundedCornerShape(28.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)),
                    shadowElevation = 8.dp,
                ) {
                    if (!expanded) {
                        Row(
                            modifier = dragHandleModifier
                                .clickable { controlsExpanded = true }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "●",
                                color = if (connectionStatus == "Подключено") {
                                    Color(0xFF66BB6A)
                                } else {
                                    Color(0xFFFFB74D)
                                },
                            )
                            Text(connectionStatus)
                        }
                    } else {
                        androidx.compose.foundation.layout.Column(
                            modifier = Modifier
                                .widthIn(max = panelMaxWidth)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = dragHandleModifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    "●",
                                    color = if (connectionStatus == "Подключено") {
                                        Color(0xFF66BB6A)
                                    } else {
                                        Color(0xFFFFB74D)
                                    },
                                )
                                Text("Рабочий стол · $connectionStatus")
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = { controlsExpanded = false }) {
                                    Text("Свернуть")
                                }
                            }

                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Button(
                                    onClick = {
                                        val nextMode =
                                            if (activeMode == RemoteVncView.CONTROL_TOUCHPAD) {
                                                RemoteVncView.CONTROL_DIRECT
                                            } else {
                                                RemoteVncView.CONTROL_TOUCHPAD
                                            }
                                        updateInputSettings(mode = nextMode)
                                    },
                                ) {
                                    Text(
                                        if (activeMode == RemoteVncView.CONTROL_TOUCHPAD) {
                                            "Тачпад"
                                        } else {
                                            "Прямое касание"
                                        },
                                    )
                                }
                                Button(onClick = { showSettings = !showSettings }) {
                                    Text("Настройки")
                                }
                                Button(onClick = { showKeyPanel = !showKeyPanel }) {
                                    Text("Клавиши")
                                }
                                Button(
                                    onClick = {
                                        showKeyboard = !showKeyboard
                                        if (!showKeyboard) focusManager.clearFocus()
                                    },
                                ) {
                                    Text(
                                        if (showKeyboard) "Скрыть клавиатуру"
                                        else "Показать клавиатуру",
                                    )
                                }
                                Button(onClick = onExit) { Text("Закрыть") }
                                Button(
                                    onClick = {
                                        scope.launch {
                                            onStopDesktop()
                                            onExit()
                                        }
                                    },
                                ) { Text("Остановить") }
                            }

                            ContainerResourceWidget()

                            if (showSettings) {
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("Скорость ${speed}%")
                                    Slider(
                                        value = speed.toFloat(),
                                        onValueChange = {
                                            updateInputSettings(speedPercent = it.toInt())
                                        },
                                        valueRange = 25f..300f,
                                        steps = 10,
                                        modifier = Modifier.size(width = 180.dp, height = 32.dp),
                                    )
                                    Checkbox(
                                        checked = scrollInverted,
                                        onCheckedChange = { updateInputSettings(invert = it) },
                                    )
                                    Text("Инвертировать прокрутку")
                                }
                            }

                            if (showKeyPanel) {
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    ScreenKey(display, "Esc", RemoteVncView.KEYSYM_ESCAPE)
                                    ScreenKey(display, "Tab", RemoteVncView.KEYSYM_TAB)
                                    ScreenModifierKey(
                                        "Ctrl",
                                        RemoteVncView.KEYSYM_CTRL_LEFT,
                                        RemoteVncView.KEYSYM_CTRL_RIGHT,
                                        stickyModifiers,
                                        ::toggleModifier,
                                    )
                                    ScreenModifierKey(
                                        "Alt",
                                        RemoteVncView.KEYSYM_ALT_LEFT,
                                        RemoteVncView.KEYSYM_ALT_RIGHT,
                                        stickyModifiers,
                                        ::toggleModifier,
                                    )
                                    ScreenModifierKey(
                                        "Super",
                                        RemoteVncView.KEYSYM_SUPER_LEFT,
                                        RemoteVncView.KEYSYM_SUPER_RIGHT,
                                        stickyModifiers,
                                        ::toggleModifier,
                                    )
                                    ScreenKey(display, "←", RemoteVncView.KEYSYM_LEFT)
                                    ScreenKey(display, "↑", RemoteVncView.KEYSYM_UP)
                                    ScreenKey(display, "→", RemoteVncView.KEYSYM_RIGHT)
                                    ScreenKey(display, "↓", RemoteVncView.KEYSYM_DOWN)
                                    (0..11).forEach { offset ->
                                        ScreenKey(
                                            display,
                                            "F${offset + 1}",
                                            RemoteVncView.KEYSYM_F1 + offset,
                                        )
                                    }
                                }
                            }

                            if (showKeyboard) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    OutlinedTextField(
                                        value = keyboardText,
                                        onValueChange = { keyboardText = it },
                                        modifier = Modifier
                                            .weight(1f)
                                            .focusRequester(focusRequester),
                                        label = { Text("Текст для Linux") },
                                        singleLine = true,
                                    )
                                    Button(
                                        onClick = {
                                            sendSoftText()
                                            focusRequester.requestFocus()
                                            keyboardController?.show()
                                        },
                                    ) { Text("Отправить") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScreenKey(display: RemoteVncView, label: String, keysym: Int) {
    Button(
        onClick = {
            display.requestFocus()
            display.sendKeyPress(keysym)
        },
    ) { Text(label) }
}

@Composable
private fun ScreenModifierKey(
    label: String,
    leftKeysym: Int,
    rightKeysym: Int,
    activeModifiers: List<Int>,
    onToggle: (Int) -> Unit,
) {
    val active = leftKeysym in activeModifiers || rightKeysym in activeModifiers
    Button(
        onClick = {
            onToggle(if (leftKeysym in activeModifiers) leftKeysym else rightKeysym)
        },
    ) {
        Text(if (active) "$label ●" else label)
    }
}

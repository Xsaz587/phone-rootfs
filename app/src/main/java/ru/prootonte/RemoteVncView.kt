package ru.prootonte

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

data class VncFrameStatistics(
    val width: Int,
    val height: Int,
    val averageRed: Long,
    val averageGreen: Long,
    val averageBlue: Long,
    val nonBlackPixels: Long,
    val totalPixels: Long,
)

class RemoteVncView(
    context: Context,
    scalePercent: Int = 100,
) : View(context) {
    private val frameLock = Any()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val cursorPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val frameDestination = RectF()
    private val cursorDestination = RectF()
    private val scaleFactor = scalePercent.coerceIn(50, 150) / 100f
    private val longPressHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var frameBuffer: Bitmap? = null
    private var viewMetricsLogged = false
    private var cursorBitmap: Bitmap? = null
    private var cursorHotspotX = 0
    private var cursorHotspotY = 0
    private var pointerX = -1
    private var pointerY = -1
    private var controlMode = "touchpad"
    private var cursorSpeedPercent = 100
    private var invertScroll = false
    private var touchButtonMask = 0
    private var mouseButtonMask = 0
    private var mouseRawButtonState = 0
    private var touchDownTime = 0L
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastCentroidX = 0f
    private var lastCentroidY = 0f
    private var multiTouchStartX = 0f
    private var multiTouchStartY = 0f
    private var verticalScrollRemainder = 0f
    private var horizontalScrollRemainder = 0f
    private var activeTouchPointers = 0
    private var maxTouchPointers = 0
    private var tapCandidate = false
    private var dragging = false
    private val pressedKeysyms = mutableSetOf<Int>()
    private val pressedHardwareKeys = mutableMapOf<Int, Int>()
    var onPointerEvent: ((x: Int, y: Int, buttonMask: Int) -> Unit)? = null
    var onKeyEvent: ((keysym: Int, down: Boolean) -> Unit)? = null
    private val longPressRunnable = Runnable {
        if (controlMode == CONTROL_TOUCHPAD && activeTouchPointers == 1 &&
            maxTouchPointers == 1 && tapCandidate && !dragging
        ) {
            dragging = true
            touchButtonMask = touchButtonMask or POINTER_LEFT
            sendPointerEvent()
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
        pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_ARROW)
    }

    val remoteWidth: Int
        get() = synchronized(frameLock) { frameBuffer?.width ?: 0 }

    val remoteHeight: Int
        get() = synchronized(frameLock) { frameBuffer?.height ?: 0 }

    fun setInputSettings(mode: String, speedPercent: Int, invertScroll: Boolean) {
        controlMode = if (mode == CONTROL_DIRECT) CONTROL_DIRECT else CONTROL_TOUCHPAD
        cursorSpeedPercent = speedPercent.coerceIn(25, 300)
        this.invertScroll = invertScroll
    }

    fun sendKeyPress(keysym: Int) {
        onKeyEvent?.invoke(keysym, true)
        onKeyEvent?.invoke(keysym, false)
    }

    fun setRemoteCursor(
        pixels: IntArray?,
        width: Int,
        height: Int,
        hotspotX: Int = 0,
        hotspotY: Int = 0,
    ) {
        synchronized(frameLock) {
            cursorBitmap?.recycle()
            cursorBitmap = if (pixels == null || width <= 0 || height <= 0) {
                null
            } else {
                Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            }
            cursorHotspotX = hotspotX.coerceIn(0, (width - 1).coerceAtLeast(0))
            cursorHotspotY = hotspotY.coerceIn(0, (height - 1).coerceAtLeast(0))
        }
        redrawFrame()
    }

    fun setRemotePointer(x: Int, y: Int) {
        synchronized(frameLock) {
            if (frameBuffer == null) return
            pointerX = x.coerceIn(0, frameBuffer!!.width - 1)
            pointerY = y.coerceIn(0, frameBuffer!!.height - 1)
        }
        redrawFrame()
    }

    fun setFrameSize(width: Int, height: Int) {
        require(width > 0 && height > 0)
        synchronized(frameLock) {
            if (frameBuffer?.width == width && frameBuffer?.height == height) return
            frameBuffer?.recycle()
            frameBuffer = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                setHasAlpha(false)
            }
            frameBuffer?.eraseColor(Color.BLACK)
            if (pointerX < 0 || pointerY < 0) {
                pointerX = width / 2
                pointerY = height / 2
            } else {
                pointerX = pointerX.coerceIn(0, width - 1)
                pointerY = pointerY.coerceIn(0, height - 1)
            }
        }
        redrawFrame()
    }

    fun frameStatistics(): VncFrameStatistics = synchronized(frameLock) {
        val bitmap = checkNotNull(frameBuffer) { "VNC framebuffer ещё не создан" }
        val chunkHeight = min(STATS_ROWS_PER_CHUNK, bitmap.height)
        val pixels = IntArray(bitmap.width * chunkHeight)
        var red = 0L
        var green = 0L
        var blue = 0L
        var nonBlackPixels = 0L
        var row = 0
        while (row < bitmap.height) {
            val rows = min(chunkHeight, bitmap.height - row)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, row, bitmap.width, rows)
            for (index in 0 until bitmap.width * rows) {
                val pixel = pixels[index]
                val pixelRed = pixel ushr 16 and 0xff
                val pixelGreen = pixel ushr 8 and 0xff
                val pixelBlue = pixel and 0xff
                red += pixelRed
                green += pixelGreen
                blue += pixelBlue
                if (pixelRed != 0 || pixelGreen != 0 || pixelBlue != 0) nonBlackPixels++
            }
            row += rows
        }
        val totalPixels = bitmap.width.toLong() * bitmap.height
        VncFrameStatistics(
            width = bitmap.width,
            height = bitmap.height,
            averageRed = red / totalPixels,
            averageGreen = green / totalPixels,
            averageBlue = blue / totalPixels,
            nonBlackPixels = nonBlackPixels,
            totalPixels = totalPixels,
        )
    }

    fun redrawFrame() {
        postInvalidateOnAnimation()
    }

    fun updateRect(x: Int, y: Int, width: Int, height: Int, pixels: IntArray) {
        if (width <= 0 || height <= 0) return
        synchronized(frameLock) {
            val bitmap = frameBuffer ?: return
            require(x >= 0 && y >= 0 && x + width <= bitmap.width && y + height <= bitmap.height)
            bitmap.setPixels(pixels, 0, width, x, y, width, height)
        }
    }

    fun fillRect(x: Int, y: Int, width: Int, height: Int, color: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(frameLock) {
            val bitmap = frameBuffer ?: return
            require(x >= 0 && y >= 0 && x + width <= bitmap.width && y + height <= bitmap.height)
            val pixels = IntArray(width) { color }
            repeat(height) { row ->
                bitmap.setPixels(pixels, 0, width, x, y + row, width, 1)
            }
        }
    }

    fun copyRect(sourceX: Int, sourceY: Int, x: Int, y: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(frameLock) {
            val bitmap = frameBuffer ?: return
            require(
                sourceX >= 0 && sourceY >= 0 && x >= 0 && y >= 0 &&
                    sourceX + width <= bitmap.width && sourceY + height <= bitmap.height &&
                    x + width <= bitmap.width && y + height <= bitmap.height,
            )
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, sourceX, sourceY, width, height)
            bitmap.setPixels(pixels, 0, width, x, y, width, height)
        }
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        logViewMetrics()
    }

    private fun logViewMetrics() {
        if (viewMetricsLogged || width <= 0 || height <= 0) return
        val remote = synchronized(frameLock) { frameBuffer }
        if (remote == null) return
        val scale = min(width.toFloat() / remote.width, height.toFloat() / remote.height) * scaleFactor
        Log.i(TAG, "VNC View ${width}x$height, framebuffer=${remote.width}x${remote.height}, scale=$scale")
        viewMetricsLogged = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        logViewMetrics()
        canvas.drawColor(Color.BLACK)
        synchronized(frameLock) {
            frameBuffer?.let { bitmap ->
                val scale = if (width > 0 && height > 0) {
                    min(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height) * scaleFactor
                } else {
                    0f
                }
                if (scale <= 0f) return
                val left = (width - bitmap.width * scale) / 2f
                val top = (height - bitmap.height * scale) / 2f
                frameDestination.set(
                    left,
                    top,
                    left + bitmap.width * scale,
                    top + bitmap.height * scale,
                )
                canvas.drawBitmap(
                    bitmap,
                    null,
                    frameDestination,
                    paint,
                )
                drawRemoteCursor(canvas, DrawingGeometry(scale, left, top))
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        requestFocus()
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return handleMouseTouch(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> beginTouch(event)
            MotionEvent.ACTION_POINTER_DOWN -> {
                longPressHandler.removeCallbacks(longPressRunnable)
                activeTouchPointers = event.pointerCount
                maxTouchPointers = maxOf(maxTouchPointers, activeTouchPointers)
                updateCentroid(event)
                multiTouchStartX = lastCentroidX
                multiTouchStartY = lastCentroidY
            }
            MotionEvent.ACTION_MOVE -> moveTouch(event)
            MotionEvent.ACTION_POINTER_UP -> {
                activeTouchPointers = (event.pointerCount - 1).coerceAtLeast(0)
                if (activeTouchPointers == 1) {
                    val remainingIndex = if (event.actionIndex == 0) 1 else 0
                    lastTouchX = event.getX(remainingIndex)
                    lastTouchY = event.getY(remainingIndex)
                }
            }
            MotionEvent.ACTION_UP -> endTouch(event)
            MotionEvent.ACTION_CANCEL -> cancelTouch()
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) return super.onGenericMotionEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (!hasPointerCapture() && isAttachedToWindow) {
                    requestFocus()
                    requestPointerCapture()
                }
            }
            MotionEvent.ACTION_SCROLL -> handleMouseScroll(event)
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE ->
                syncMouseButtons(event.buttonState)
        }
        return true
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                moveCursorRelative(
                    event.getAxisValue(MotionEvent.AXIS_RELATIVE_X),
                    event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y),
                    accelerate = false,
                )
                syncMouseButtons(event.buttonState)
                handleMouseScroll(event)
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE ->
                syncMouseButtons(event.buttonState)
            MotionEvent.ACTION_SCROLL -> handleMouseScroll(event)
        }
        return true
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        pointerIcon = PointerIcon.getSystemIcon(
            context,
            if (hasCapture) PointerIcon.TYPE_NULL else PointerIcon.TYPE_ARROW,
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (dispatchAndroidKeyEvent(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    fun dispatchAndroidKeyEvent(event: KeyEvent): Boolean {
        val keysym = keysymFor(event) ?: return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            val heldKeysym = pressedHardwareKeys[event.keyCode]
            if (heldKeysym == null) {
                pressedHardwareKeys[event.keyCode] = keysym
                if (pressedKeysyms.add(keysym)) onKeyEvent?.invoke(keysym, true)
            } else if (event.repeatCount > 0 && !isModifierKeysym(heldKeysym)) {
                onKeyEvent?.invoke(heldKeysym, true)
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            val heldKeysym = pressedHardwareKeys.remove(event.keyCode) ?: keysym
            if (heldKeysym !in pressedHardwareKeys.values && pressedKeysyms.remove(heldKeysym)) {
                onKeyEvent?.invoke(heldKeysym, false)
            }
        } else {
            return false
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (dispatchAndroidKeyEvent(event)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        val characters = event.characters ?: return super.onKeyMultiple(keyCode, repeatCount, event)
        characters.codePoints().forEach { codePoint ->
            val keysym = unicodeToKeysym(codePoint)
            sendKeyPress(keysym)
        }
        return true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) releaseHeldInputs()
    }

    override fun onDetachedFromWindow() {
        longPressHandler.removeCallbacks(longPressRunnable)
        if (hasPointerCapture()) releasePointerCapture()
        releaseHeldInputs()
        super.onDetachedFromWindow()
    }

    private fun beginTouch(event: MotionEvent) {
        activeTouchPointers = 1
        maxTouchPointers = 1
        tapCandidate = true
        dragging = false
        touchDownTime = event.eventTime
        touchDownX = event.x
        touchDownY = event.y
        lastTouchX = event.x
        lastTouchY = event.y
        if (controlMode == CONTROL_DIRECT) moveCursorAbsolute(event.x, event.y)
        else initializePointer()
        longPressHandler.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
    }

    private fun moveTouch(event: MotionEvent) {
        if (event.pointerCount >= 2) {
            if (maxTouchPointers == 2 && event.pointerCount == 2) {
                val deltaX = lastCentroidX - centroidX(event)
                val deltaY = lastCentroidY - centroidY(event)
                horizontalScrollRemainder += deltaX
                verticalScrollRemainder += deltaY
                if (abs(deltaX) + abs(deltaY) > touchSlop) tapCandidate = false
                emitTouchScroll()
            } else if (maxTouchPointers >= 3 &&
                (abs(centroidX(event) - multiTouchStartX) > touchSlop ||
                    abs(centroidY(event) - multiTouchStartY) > touchSlop)
            ) {
                tapCandidate = false
            }
            updateCentroid(event)
            return
        }

        if (activeTouchPointers != 1) return
        val dx = event.x - lastTouchX
        val dy = event.y - lastTouchY
        lastTouchX = event.x
        lastTouchY = event.y
        if (controlMode == CONTROL_DIRECT) {
            moveCursorAbsolute(event.x, event.y)
            if (abs(event.x - touchDownX) > touchSlop || abs(event.y - touchDownY) > touchSlop) {
                tapCandidate = false
            }
            return
        }
        if (!dragging && (abs(event.x - touchDownX) > touchSlop ||
                abs(event.y - touchDownY) > touchSlop)
        ) {
            longPressHandler.removeCallbacks(longPressRunnable)
            tapCandidate = false
        }
        if (dragging || !tapCandidate) moveCursorRelative(dx, dy, accelerate = true)
    }

    private fun endTouch(event: MotionEvent) {
        longPressHandler.removeCallbacks(longPressRunnable)
        activeTouchPointers = 0
        if (dragging) {
            touchButtonMask = touchButtonMask and POINTER_LEFT.inv()
            sendPointerEvent()
        } else if (tapCandidate && event.eventTime - touchDownTime <= MAX_TAP_DURATION_MS) {
            val button = when (maxTouchPointers) {
                1 -> POINTER_LEFT
                2 -> POINTER_RIGHT
                else -> POINTER_MIDDLE
            }
            performClick()
            sendClick(button)
        }
        tapCandidate = false
        dragging = false
        maxTouchPointers = 0
    }

    private fun cancelTouch() {
        longPressHandler.removeCallbacks(longPressRunnable)
        activeTouchPointers = 0
        maxTouchPointers = 0
        tapCandidate = false
        dragging = false
        touchButtonMask = 0
        sendPointerEvent()
    }

    private fun updateCentroid(event: MotionEvent) {
        lastCentroidX = centroidX(event)
        lastCentroidY = centroidY(event)
    }

    private fun centroidX(event: MotionEvent): Float {
        val count = min(event.pointerCount, 2)
        return (0 until count).sumOf { event.getX(it).toDouble() }.toFloat() / count
    }

    private fun centroidY(event: MotionEvent): Float {
        val count = min(event.pointerCount, 2)
        return (0 until count).sumOf { event.getY(it).toDouble() }.toFloat() / count
    }

    private fun emitTouchScroll() {
        val scrollThreshold = TOUCH_SCROLL_STEP_PX
        while (abs(verticalScrollRemainder) >= scrollThreshold) {
            val up = verticalScrollRemainder > 0
            verticalScrollRemainder += if (up) -scrollThreshold else scrollThreshold
            emitWheel(if (up xor invertScroll) WHEEL_UP else WHEEL_DOWN)
            tapCandidate = false
        }
        while (abs(horizontalScrollRemainder) >= scrollThreshold) {
            val left = horizontalScrollRemainder > 0
            horizontalScrollRemainder += if (left) -scrollThreshold else scrollThreshold
            emitWheel(if (left xor invertScroll) WHEEL_LEFT else WHEEL_RIGHT)
            tapCandidate = false
        }
    }

    private fun handleMouseScroll(event: MotionEvent) {
        val vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val horizontal = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        verticalScrollRemainder += if (invertScroll) -vertical else vertical
        horizontalScrollRemainder += if (invertScroll) -horizontal else horizontal
        while (abs(verticalScrollRemainder) >= 1f) {
            val up = verticalScrollRemainder > 0
            verticalScrollRemainder += if (up) -1f else 1f
            emitWheel(if (up) WHEEL_UP else WHEEL_DOWN)
        }
        while (abs(horizontalScrollRemainder) >= 1f) {
            val left = horizontalScrollRemainder > 0
            horizontalScrollRemainder += if (left) -1f else 1f
            emitWheel(if (left) WHEEL_LEFT else WHEEL_RIGHT)
        }
    }

    private fun handleMouseTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (!hasPointerCapture()) moveCursorAbsolute(event.x, event.y)
                syncMouseButtons(event.buttonState)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> syncMouseButtons(0)
        }
        return true
    }

    private fun syncMouseButtons(buttonState: Int) {
        var newMask = 0
        if (buttonState and MotionEvent.BUTTON_PRIMARY != 0) newMask = newMask or POINTER_LEFT
        if (buttonState and MotionEvent.BUTTON_SECONDARY != 0) newMask = newMask or POINTER_RIGHT
        if (buttonState and MotionEvent.BUTTON_TERTIARY != 0) newMask = newMask or POINTER_MIDDLE
        val oldState = mouseRawButtonState
        mouseRawButtonState = buttonState
        mouseButtonMask = newMask
        sendPointerEvent()
        syncExtraMouseButton(oldState, buttonState, MotionEvent.BUTTON_BACK, KEYSYM_XF86_BACK)
        syncExtraMouseButton(oldState, buttonState, MotionEvent.BUTTON_FORWARD, KEYSYM_XF86_FORWARD)
    }

    private fun syncExtraMouseButton(
        oldState: Int,
        newState: Int,
        androidButton: Int,
        keysym: Int,
    ) {
        val wasDown = oldState and androidButton != 0
        val isDown = newState and androidButton != 0
        if (wasDown != isDown) onKeyEvent?.invoke(keysym, isDown)
    }

    private fun moveCursorRelative(dx: Float, dy: Float, accelerate: Boolean) {
        val distance = sqrt(dx * dx + dy * dy)
        val acceleration = if (accelerate) 1f + min(distance / TOUCH_ACCELERATION_DISTANCE, 0.35f) else 1f
        val factor = cursorSpeedPercent / 100f * acceleration / currentDisplayScale()
        val (oldX, oldY) = synchronized(frameLock) {
            val bitmap = frameBuffer ?: return
            if (pointerX < 0 || pointerY < 0) return
            val old = pointerX to pointerY
            pointerX = (pointerX + dx * factor).toInt().coerceIn(0, bitmap.width - 1)
            pointerY = (pointerY + dy * factor).toInt().coerceIn(0, bitmap.height - 1)
            old
        }
        val moved = synchronized(frameLock) { oldX != pointerX || oldY != pointerY }
        if (moved || combinedButtonMask() != 0) sendPointerEvent()
        redrawFrame()
    }

    private fun moveCursorAbsolute(x: Float, y: Float) {
        synchronized(frameLock) {
            val bitmap = frameBuffer ?: return
            val geometry = drawingGeometry(bitmap)
            if (geometry.scale <= 0f) return
            pointerX = ((x - geometry.left) / geometry.scale).toInt().coerceIn(0, bitmap.width - 1)
            pointerY = ((y - geometry.top) / geometry.scale).toInt().coerceIn(0, bitmap.height - 1)
        }
        sendPointerEvent()
        redrawFrame()
    }

    private fun initializePointer() {
        if (pointerX < 0 || pointerY < 0) setRemotePointer(remoteWidth / 2, remoteHeight / 2)
    }

    private fun sendClick(button: Int) {
        touchButtonMask = touchButtonMask or button
        sendPointerEvent()
        touchButtonMask = touchButtonMask and button.inv()
        sendPointerEvent()
    }

    private fun emitWheel(wheelMask: Int) {
        onPointerEvent?.invoke(pointerX.coerceAtLeast(0), pointerY.coerceAtLeast(0),
            combinedButtonMask() or wheelMask)
        sendPointerEvent()
    }

    private fun sendPointerEvent() {
        val (x, y) = synchronized(frameLock) {
            pointerX.coerceAtLeast(0) to pointerY.coerceAtLeast(0)
        }
        onPointerEvent?.invoke(
            x,
            y,
            combinedButtonMask(),
        )
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun combinedButtonMask(): Int = touchButtonMask or mouseButtonMask

    private fun keysymFor(event: KeyEvent): Int? {
        val special = when (event.keyCode) {
            KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BACK -> KEYSYM_ESCAPE
            KeyEvent.KEYCODE_TAB -> KEYSYM_TAB
            KeyEvent.KEYCODE_ENTER -> KEYSYM_RETURN
            KeyEvent.KEYCODE_NUMPAD_ENTER -> KEYSYM_KP_ENTER
            KeyEvent.KEYCODE_DEL -> KEYSYM_BACKSPACE
            KeyEvent.KEYCODE_FORWARD_DEL -> KEYSYM_DELETE
            KeyEvent.KEYCODE_INSERT -> KEYSYM_INSERT
            KeyEvent.KEYCODE_MOVE_HOME -> KEYSYM_HOME
            KeyEvent.KEYCODE_MOVE_END -> KEYSYM_END
            KeyEvent.KEYCODE_PAGE_UP -> KEYSYM_PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> KEYSYM_PAGE_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> KEYSYM_LEFT
            KeyEvent.KEYCODE_DPAD_UP -> KEYSYM_UP
            KeyEvent.KEYCODE_DPAD_RIGHT -> KEYSYM_RIGHT
            KeyEvent.KEYCODE_DPAD_DOWN -> KEYSYM_DOWN
            KeyEvent.KEYCODE_SHIFT_LEFT -> KEYSYM_SHIFT_LEFT
            KeyEvent.KEYCODE_SHIFT_RIGHT -> KEYSYM_SHIFT_RIGHT
            KeyEvent.KEYCODE_CTRL_LEFT -> KEYSYM_CTRL_LEFT
            KeyEvent.KEYCODE_CTRL_RIGHT -> KEYSYM_CTRL_RIGHT
            KeyEvent.KEYCODE_ALT_LEFT -> KEYSYM_ALT_LEFT
            KeyEvent.KEYCODE_ALT_RIGHT -> KEYSYM_ALT_RIGHT
            KeyEvent.KEYCODE_META_LEFT -> KEYSYM_SUPER_LEFT
            KeyEvent.KEYCODE_META_RIGHT -> KEYSYM_SUPER_RIGHT
            KeyEvent.KEYCODE_CAPS_LOCK -> KEYSYM_CAPS_LOCK
            KeyEvent.KEYCODE_NUM_LOCK -> KEYSYM_NUM_LOCK
            KeyEvent.KEYCODE_SCROLL_LOCK -> KEYSYM_SCROLL_LOCK
            KeyEvent.KEYCODE_SYSRQ -> KEYSYM_PRINT
            KeyEvent.KEYCODE_MENU -> KEYSYM_MENU
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
                KEYSYM_F1 + event.keyCode - KeyEvent.KEYCODE_F1
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ->
                KEYSYM_KP_0 + event.keyCode - KeyEvent.KEYCODE_NUMPAD_0
            else -> null
        }
        if (special != null) return special
        val unicode = event.getUnicodeChar(
            event.metaState and (
                KeyEvent.META_SHIFT_ON or KeyEvent.META_CAPS_LOCK_ON or KeyEvent.META_ALT_ON
                ),
        )
        return unicode.takeIf { it > 0 }?.let(::unicodeToKeysym)
    }

    private fun unicodeToKeysym(codePoint: Int): Int =
        if (codePoint <= 0xff) codePoint else codePoint or 0x01000000

    private fun isModifierKeysym(keysym: Int): Boolean =
        keysym in KEYSYM_SHIFT_LEFT..KEYSYM_HYPER_RIGHT

    private fun releaseHeldInputs() {
        longPressHandler.removeCallbacks(longPressRunnable)
        pressedHardwareKeys.values.distinct().forEach { onKeyEvent?.invoke(it, false) }
        pressedHardwareKeys.clear()
        pressedKeysyms.clear()
        if (touchButtonMask != 0 || mouseButtonMask != 0) {
            touchButtonMask = 0
            mouseButtonMask = 0
            sendPointerEvent()
        }
    }

    private fun drawingGeometry(bitmap: Bitmap): DrawingGeometry {
        val scale = min(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height) * scaleFactor
        val left = (width - bitmap.width * scale) / 2f
        val top = (height - bitmap.height * scale) / 2f
        return DrawingGeometry(scale, left, top)
    }

    private fun currentDisplayScale(): Float =
        synchronized(frameLock) { frameBuffer?.let(::drawingGeometry)?.scale }?.takeIf { it > 0f } ?: 1f

    private fun drawRemoteCursor(canvas: Canvas, geometry: DrawingGeometry) {
        val cursor = cursorBitmap ?: return
        if (pointerX < 0 || pointerY < 0) return
        val left = geometry.left + (pointerX - cursorHotspotX) * geometry.scale
        val top = geometry.top + (pointerY - cursorHotspotY) * geometry.scale
        cursorDestination.set(
            left,
            top,
            left + cursor.width * geometry.scale,
            top + cursor.height * geometry.scale,
        )
        canvas.drawBitmap(cursor, null, cursorDestination, cursorPaint)
    }

    private data class DrawingGeometry(val scale: Float, val left: Float, val top: Float)

    companion object {
        private const val TAG = "RemoteVncView"
        private const val STATS_ROWS_PER_CHUNK = 64
        const val CONTROL_TOUCHPAD = "touchpad"
        const val CONTROL_DIRECT = "direct"
        const val POINTER_LEFT = 1
        const val POINTER_MIDDLE = 2
        const val POINTER_RIGHT = 4
        const val WHEEL_UP = 8
        const val WHEEL_DOWN = 16
        const val WHEEL_LEFT = 32
        const val WHEEL_RIGHT = 64

        const val KEYSYM_ESCAPE = 0xff1b
        const val KEYSYM_TAB = 0xff09
        const val KEYSYM_RETURN = 0xff0d
        const val KEYSYM_KP_ENTER = 0xff8d
        const val KEYSYM_BACKSPACE = 0xff08
        const val KEYSYM_DELETE = 0xffff
        const val KEYSYM_INSERT = 0xff63
        const val KEYSYM_HOME = 0xff50
        const val KEYSYM_END = 0xff57
        const val KEYSYM_PAGE_UP = 0xff55
        const val KEYSYM_PAGE_DOWN = 0xff56
        const val KEYSYM_LEFT = 0xff51
        const val KEYSYM_UP = 0xff52
        const val KEYSYM_RIGHT = 0xff53
        const val KEYSYM_DOWN = 0xff54
        const val KEYSYM_SHIFT_LEFT = 0xffe1
        const val KEYSYM_SHIFT_RIGHT = 0xffe2
        const val KEYSYM_CTRL_LEFT = 0xffe3
        const val KEYSYM_CTRL_RIGHT = 0xffe4
        const val KEYSYM_CAPS_LOCK = 0xffe5
        const val KEYSYM_ALT_LEFT = 0xffe9
        const val KEYSYM_ALT_RIGHT = 0xffea
        const val KEYSYM_NUM_LOCK = 0xff7f
        const val KEYSYM_SCROLL_LOCK = 0xff14
        const val KEYSYM_SUPER_LEFT = 0xffeb
        const val KEYSYM_SUPER_RIGHT = 0xffec
        const val KEYSYM_HYPER_LEFT = 0xffed
        const val KEYSYM_HYPER_RIGHT = 0xffee
        const val KEYSYM_PRINT = 0xff61
        const val KEYSYM_MENU = 0xff67
        const val KEYSYM_XF86_BACK = 0x1008ff26
        const val KEYSYM_XF86_FORWARD = 0x1008ff27
        const val KEYSYM_F1 = 0xffbe
        const val KEYSYM_KP_0 = 0xffb0

        private const val MAX_TAP_DURATION_MS = 700L
        private const val TOUCH_SCROLL_STEP_PX = 24f
        private const val TOUCH_ACCELERATION_DISTANCE = 48f
    }
}

package io.github.hientrannt.hmacviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** What the view asks the session to send; coordinates are remote screen pixels. */
interface RemoteInputSink {
    fun pointer(x: Int, y: Int)
    fun button(button: Int, pressed: Boolean, x: Int, y: Int)
    fun scroll(steps: Float)
    fun text(text: String)
    fun key(key: RemoteKey)
    /** A physical keyboard key. [text] is what VNC/RDP type for it, [ch] the
     *  character Windows reports, [system] whether Alt is held. */
    fun hardwareKey(key: WinKey, down: Boolean, text: String?, ch: Int, system: Boolean)
}

/**
 * Shows the remote screen and turns touches into mouse input.
 *
 * Touchpad mode (default) works like a laptop trackpad: sliding a finger
 * moves the cursor and a tap clicks where the cursor is. Direct mode puts the
 * cursor under the finger and a tap clicks where the finger came down. In
 * both, pressing and holding and then letting go is a right click (as is a
 * two-finger tap), pressing and holding and then sliding drags with the left
 * button, two fingers scroll, pinch zooms around the cursor, and a zoomed
 * view follows the cursor. A slide without holding first never presses a
 * button, so a tap that slips cannot drag anything.
 *
 * A mouse or touchpad (Samsung DeX, Bluetooth) points directly: the remote
 * cursor follows it, its buttons click and its wheel scrolls. Hardware
 * keyboards send real key downs and ups, so shortcuts like Ctrl+C work.
 */
class RemoteScreenView(context: Context, private val sink: RemoteInputSink) : View(context) {
    var bitmap: Bitmap? = null
        set(value) {
            val resized = value?.width != field?.width || value?.height != field?.height
            field = value
            if (resized && value != null) { cursorX = value.width / 2f; cursorY = value.height / 2f; panX = 0f; panY = 0f }
            invalidate()
        }

    var touchpadMode = true
    /** Fill covers the whole display, cropping the desktop (foldables, tall
     *  phones); off fits it inside with black bars. */
    var fillScreen = true
        set(value) { field = value; followCursor(); invalidate() }
    /** Zoom over the fitted or filled size, 1 to 6. */
    var zoom = 1f
        set(value) { field = value.coerceIn(1f, MAX_ZOOM); followCursor(); invalidate() }
    /** Height of whatever covers the bottom of the view (the on-screen
     *  keyboard and its key bar): the cursor is kept above it. */
    var bottomInset = 0
        set(value) { field = value; followCursor(); invalidate() }

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    /** How far a finger may slip and still tap in direct mode, where a fingertip covers its target. */
    private val directTapSlop = 16 * density
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val cursorEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.5f * density; strokeJoin = Paint.Join.ROUND
    }
    private var panX = 0f
    private var panY = 0f
    private var cursorX = 0f
    private var cursorY = 0f

    // Gesture state.
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    /** The finger has been held still long enough: letting go is a right click, sliding drags. */
    private var armed = false
    /** The left button is down for a drag. */
    private var dragging = false
    private var multiTouch = false
    private var multiMoved = false
    private var multiStart = 0L
    private var lastFocusY = 0f
    private var scaled = false
    private var composing = ""
    /** Hardware keys held: Windows character and Alt state from the key down. */
    private val heldKeys = HashMap<Int, Pair<Int, Boolean>>()
    private val mouseButtons = HashSet<Int>()

    private val holdStart = Runnable {
        if (moved || multiTouch) return@Runnable
        armed = true
        if (!touchpadMode) {
            placeCursor(downX, downY)
            sendCursor()
        }
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    private fun scale(b: Bitmap): Float {
        val x = width / b.width.toFloat()
        val y = height / b.height.toFloat()
        // Fill only when the display and the desktop face the same way: a
        // landscape desktop filled onto a portrait screen would show a third of it.
        val fills = fillScreen && (width >= height) == (b.width >= b.height)
        return (if (fills) max(x, y) else min(x, y)) * zoom
    }
    private fun originX(b: Bitmap) = (width - b.width * scale(b)) / 2 + panX
    private fun originY(b: Bitmap) = (height - b.height * scale(b)) / 2 + panY

    private fun clampPan() {
        val b = bitmap ?: return
        val s = scale(b)
        val spareX = max(0f, (b.width * s - width) / 2)
        val spareY = max(0f, (b.height * s - height) / 2)
        panX = panX.coerceIn(-spareX, spareX)
        // The bottom of the desktop can rise above the keyboard.
        panY = panY.coerceIn(-spareY - bottomInset, spareY)
    }

    /** Pans a zoomed view so the cursor stays inside a margin of the screen. */
    private fun followCursor(fraction: Float = 0.2f) {
        val b = bitmap ?: return
        val s = scale(b)
        val visible = (height - bottomInset).coerceAtLeast(1)
        val margin = min(width, visible) * fraction
        val x = originX(b) + cursorX * s
        val y = originY(b) + cursorY * s
        if (x < margin) panX += margin - x else if (x > width - margin) panX -= x - (width - margin)
        if (y < margin) panY += margin - y else if (y > visible - margin) panY -= y - (visible - margin)
        clampPan()
    }

    private fun placeCursor(viewX: Float, viewY: Float) {
        val b = bitmap ?: return
        val s = scale(b)
        cursorX = ((viewX - originX(b)) / s).coerceIn(0f, b.width - 1f)
        cursorY = ((viewY - originY(b)) / s).coerceIn(0f, b.height - 1f)
    }

    private fun moveCursorBy(dx: Float, dy: Float) {
        val b = bitmap ?: return
        // Faster finger movement travels further, like a trackpad.
        val speed = hypot(dx, dy) / density
        val gain = (1f + min(speed / 12f, 1.5f)) / scale(b)
        cursorX = (cursorX + dx * gain).coerceIn(0f, b.width - 1f)
        cursorY = (cursorY + dy * gain).coerceIn(0f, b.height - 1f)
    }

    private fun sendCursor() {
        sink.pointer(cursorX.toInt(), cursorY.toInt())
        followCursor()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Folding or unfolding the phone resizes the view: keep the cursor in sight.
        followCursor()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val b = bitmap ?: return
        val s = scale(b)
        canvas.save()
        canvas.translate(originX(b), originY(b))
        canvas.scale(s, s)
        canvas.drawBitmap(b, 0f, 0f, paint)
        canvas.restore()
        val x = originX(b) + cursorX * s
        val y = originY(b) + cursorY * s
        val d = density
        val arrow = Path().apply {
            moveTo(x, y); lineTo(x, y + 22 * d); lineTo(x + 5.5f * d, y + 17 * d)
            lineTo(x + 9.5f * d, y + 25.5f * d); lineTo(x + 13f * d, y + 24 * d)
            lineTo(x + 9f * d, y + 15.5f * d); lineTo(x + 16 * d, y + 15.5f * d); close()
        }
        canvas.drawPath(arrow, cursorFill)
        canvas.drawPath(arrow, cursorEdge)
    }

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val b = bitmap ?: return false
            scaled = true
            // Zoom around the cursor so the point being worked on stays put.
            val before = scale(b)
            val cx = originX(b) + cursorX * before
            val cy = originY(b) + cursorY * before
            zoom = (zoom * detector.scaleFactor).coerceIn(1f, MAX_ZOOM)
            val after = scale(b)
            panX += cx - (originX(b) + cursorX * after)
            panY += cy - (originY(b) + cursorY * after)
            clampPan()
            invalidate()
            return true
        }
    })

    // Mouse and touchpad.

    private fun isMouse(event: MotionEvent) =
        event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE || event.isFromSource(InputDevice.SOURCE_MOUSE)

    private fun pointTo(x: Float, y: Float) {
        if (bitmap == null) return
        placeCursor(x, y)
        sink.pointer(cursorX.toInt(), cursorY.toInt())
        // A cropped or zoomed screen scrolls when the pointer reaches its edge.
        followCursor(0.03f)
        invalidate()
    }

    private fun mouseButton(actionButton: Int) = when (actionButton) {
        MotionEvent.BUTTON_SECONDARY, MotionEvent.BUTTON_STYLUS_PRIMARY -> 1
        MotionEvent.BUTTON_TERTIARY -> 2
        else -> 0
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (!isMouse(event) && !event.isFromSource(InputDevice.SOURCE_TOUCHPAD)) return super.onGenericMotionEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> pointTo(event.x, event.y)
            MotionEvent.ACTION_SCROLL -> {
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v != 0f) sink.scroll(v)
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                val b = mouseButton(event.actionButton)
                mouseButtons.add(b)
                pointTo(event.x, event.y)
                sink.button(b, true, cursorX.toInt(), cursorY.toInt())
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                val b = mouseButton(event.actionButton)
                if (mouseButtons.remove(b)) {
                    placeCursor(event.x, event.y)
                    sink.button(b, false, cursorX.toInt(), cursorY.toInt())
                }
            }
            else -> return super.onGenericMotionEvent(event)
        }
        return true
    }

    /** The remote cursor is drawn instead of the system pointer. */
    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon? =
        if (isMouse(event)) PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
        else super.onResolvePointerIcon(event, pointerIndex)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isMouse(event)) {
            // Buttons arrive as ACTION_BUTTON_PRESS/RELEASE; this is the drag.
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> pointTo(event.x, event.y)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    for (b in mouseButtons) sink.button(b, false, cursorX.toInt(), cursorY.toInt())
                    mouseButtons.clear()
                }
            }
            return true
        }
        scaler.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y; lastX = event.x; lastY = event.y
                moved = false; armed = false; dragging = false; multiTouch = false; scaled = false
                postDelayed(holdStart, HOLD_MS)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(holdStart)
                if (!multiTouch) {
                    multiTouch = true; multiMoved = false; multiStart = SystemClock.uptimeMillis()
                }
                if (dragging) sink.button(0, false, cursorX.toInt(), cursorY.toInt())
                dragging = false; armed = false
                lastFocusY = focusY(event)
            }
            MotionEvent.ACTION_MOVE -> if (multiTouch) {
                if (event.pointerCount >= 2 && !scaler.isInProgress) {
                    val fy = focusY(event)
                    val dy = fy - lastFocusY
                    if (abs(dy) > 0.5f) multiMoved = true
                    // About one wheel step per 30 dp; fingers up scroll the content down.
                    if (!scaled) sink.scroll(dy / (30 * density))
                    lastFocusY = fy
                } else if (scaler.isInProgress) multiMoved = true
            } else {
                // A fingertip rolls as it taps: in direct mode a tap may slip
                // further before it counts as a slide.
                val limit = if (touchpadMode || armed) slop else directTapSlop
                if (!moved && hypot(event.x - downX, event.y - downY) > limit) {
                    moved = true
                    removeCallbacks(holdStart)
                    if (armed) {
                        // Held, then slid: drag with the left button from where it was held.
                        if (!touchpadMode) placeCursor(downX, downY)
                        dragging = true
                        sink.button(0, true, cursorX.toInt(), cursorY.toInt())
                    }
                }
                if (moved) {
                    if (touchpadMode) moveCursorBy(event.x - lastX, event.y - lastY) else placeCursor(event.x, event.y)
                    sendCursor()
                }
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_POINTER_UP -> lastFocusY = focusY(event, excluding = event.actionIndex)
            MotionEvent.ACTION_UP -> {
                removeCallbacks(holdStart)
                val quick = SystemClock.uptimeMillis() - multiStart < TAP_MS
                when {
                    multiTouch -> if (!multiMoved && !scaled && quick) click(1)
                    dragging -> sink.button(0, false, cursorX.toInt(), cursorY.toInt())
                    // Where the finger came down, not where it rolled to as it lifted.
                    !moved -> {
                        if (!touchpadMode) placeCursor(downX, downY)
                        click(if (armed) 1 else 0)
                    }
                }
                dragging = false; armed = false
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(holdStart)
                if (dragging) sink.button(0, false, cursorX.toInt(), cursorY.toInt())
                dragging = false; armed = false
            }
        }
        return true
    }

    private fun click(button: Int) {
        val (x, y) = cursorX.toInt() to cursorY.toInt()
        sink.button(button, true, x, y)
        sink.button(button, false, x, y)
        followCursor()
        invalidate()
    }

    private fun focusY(e: MotionEvent, excluding: Int = -1): Float {
        var y = 0f
        var n = 0
        for (i in 0 until e.pointerCount) if (i != excluding) { y += e.getY(i); n++ }
        return if (n == 0) lastFocusY else y / n
    }

    // Soft keyboard: committed and composing text is typed on the remote
    // computer as it changes, so IME edits (Telex, autocorrect) are mirrored.
    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        composing = ""
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                replaceComposing(text.toString()); composing = ""; return true
            }
            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                replaceComposing(text.toString()); composing = text.toString(); return true
            }
            override fun finishComposingText(): Boolean { composing = ""; return true }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength) { sink.key(RemoteKey.BACKSPACE) }
                repeat(afterLength) { sink.key(RemoteKey.DELETE) }
                return true
            }
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) typeKey(event)
                return true
            }
        }
    }

    /** Forgets the text being composed, after a typed character was used as a shortcut instead. */
    fun restartInput() {
        composing = ""
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).restartInput(this)
    }

    private fun replaceComposing(next: String) {
        val common = composing.commonPrefixWith(next).length
        repeat(composing.length - common) { sink.key(RemoteKey.BACKSPACE) }
        val added = next.substring(common)
        when {
            added == "\n" -> sink.key(RemoteKey.ENTER)
            added.isNotEmpty() -> sink.text(added)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event)
        if (hardwareKey(event, true)) return true
        return typeKey(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyUp(keyCode, event)
        if (hardwareKey(event, false)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun isHardwareKeyboard(event: KeyEvent): Boolean {
        val device = event.device ?: return false
        return !device.isVirtual && event.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD &&
            device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
    }

    /** Physical keys go as Windows key downs/ups (held keys repeat as Android repeats them). */
    private fun hardwareKey(event: KeyEvent, down: Boolean): Boolean {
        if (!isHardwareKeyboard(event)) return false
        val key = WinKey.of(event.keyCode) ?: return false
        if (!down) {
            val (ch, system) = heldKeys.remove(event.keyCode) ?: return true
            sink.hardwareKey(key, false, null, ch, system)
            return true
        }
        val shortcut = event.isCtrlPressed || event.isAltPressed || event.isMetaPressed
        val unicode = event.unicodeChar
        val printable = unicode >= 0x20 && unicode != 0x7f
        val ch = when {
            key.isModifier || shortcut -> 0
            key.ch != 0 -> key.ch
            key.text && printable && unicode < 0x10000 -> unicode
            else -> 0
        }
        val text = when {
            key.isDirectKey || !key.text -> null
            shortcut -> event.getUnicodeChar(0).takeIf { it > 0 }?.let { String(Character.toChars(it)).lowercase() }
            printable -> String(Character.toChars(unicode))
            else -> null
        }
        val system = key.isAlt || event.isAltPressed
        heldKeys[event.keyCode] = ch to system
        sink.hardwareKey(key, true, text, ch, system)
        return true
    }

    /** Lets go of every held key and button (focus lost, app in background). */
    fun releaseAll() {
        for ((code, held) in heldKeys) WinKey.of(code)?.let { sink.hardwareKey(it, false, null, held.first, held.second) }
        heldKeys.clear()
        for (b in mouseButtons) sink.button(b, false, cursorX.toInt(), cursorY.toInt())
        mouseButtons.clear()
    }

    private fun typeKey(event: KeyEvent): Boolean {
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> RemoteKey.BACKSPACE
            KeyEvent.KEYCODE_FORWARD_DEL -> RemoteKey.DELETE
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> RemoteKey.ENTER
            KeyEvent.KEYCODE_TAB -> RemoteKey.TAB
            KeyEvent.KEYCODE_ESCAPE -> RemoteKey.ESCAPE
            KeyEvent.KEYCODE_DPAD_LEFT -> RemoteKey.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> RemoteKey.RIGHT
            KeyEvent.KEYCODE_DPAD_UP -> RemoteKey.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> RemoteKey.DOWN
            KeyEvent.KEYCODE_MOVE_HOME -> RemoteKey.HOME
            KeyEvent.KEYCODE_MOVE_END -> RemoteKey.END
            KeyEvent.KEYCODE_PAGE_UP -> RemoteKey.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> RemoteKey.PAGE_DOWN
            else -> null
        }
        if (key != null) { sink.key(key); return true }
        val ch = event.unicodeChar
        if (ch > 0) { sink.text(String(Character.toChars(ch))); return true }
        return false
    }

    private companion object {
        const val MAX_ZOOM = 6f
        const val HOLD_MS = 450L
        const val TAP_MS = 300L
    }
}

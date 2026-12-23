package io.github.hientrannt.hmacviewer

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque

/**
 * Touches and types on this phone for the device that controls it. Android
 * lets only an accessibility service do that, and only once the user has
 * switched it on in Settings; [HostService] calls it while the phone is shared.
 *
 * The viewer's mouse becomes one finger: the left button is the finger on the
 * screen, so a click is a tap and a drag is a swipe that follows the pointer.
 */
class ControlService : AccessibilityService() {
    private class Step(val press: Boolean, val x: Float, val y: Float)

    private val main = Handler(Looper.getMainLooper())
    private var x = 0f
    private var y = 0f
    /** Presses and lifts not yet performed, each at the place it happened. */
    private val steps = ArrayDeque<Step>()
    /** The stroke that keeps the finger down; null while it is up. */
    private var stroke: GestureDescription.StrokeDescription? = null
    private var strokeX = 0f
    private var strokeY = 0f
    private var busy = false
    /** First half of a character outside the Basic Multilingual Plane. */
    private var highSurrogate: Char? = null

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    // Everything below may be called from any thread.

    fun pointerMove(nx: Float, ny: Float) = main.post { x = nx; y = ny; advance() }
    fun pointerDown() = main.post { steps.add(Step(true, x, y)); advance() }
    fun pointerUp() = main.post { steps.add(Step(false, x, y)); advance() }

    /** Lifts the finger if it is down and forgets what was queued. */
    fun releaseAll() = main.post {
        steps.clear()
        if (stroke != null) { steps.add(Step(false, x, y)); advance() }
    }

    fun back() = main.post { performGlobalAction(GLOBAL_ACTION_BACK) }
    fun home() = main.post { performGlobalAction(GLOBAL_ACTION_HOME) }
    fun recents() = main.post { performGlobalAction(GLOBAL_ACTION_RECENTS) }

    /** One wheel step: the content moves the way a mouse wheel moves it. */
    fun scroll(up: Boolean) = main.post {
        if (busy || stroke != null) return@post
        val distance = resources.displayMetrics.heightPixels / 5f
        val path = Path().apply { moveTo(x, y); lineTo(x, (y + if (up) distance else -distance).coerceAtLeast(1f)) }
        dispatch(GestureDescription.StrokeDescription(path, 0, 120), x, y)
    }

    /** A key going down: `vk` is the Windows virtual key, `ch` the character it types (0 if none). */
    fun key(vk: Int, ch: Int) = main.post {
        when {
            vk == VK_ESCAPE -> performGlobalAction(GLOBAL_ACTION_BACK)
            vk == VK_LWIN || vk == VK_RWIN -> performGlobalAction(GLOBAL_ACTION_HOME)
            vk == VK_BACK -> edit("", backspace = true)
            vk == VK_RETURN -> enter()
            ch >= 0x20 -> type(ch.toChar())
        }
    }

    private fun advance() {
        if (busy) return
        val held = stroke
        if (held == null) {
            // Finger up: the next press starts a touch; lifts without one are dropped.
            while (true) {
                val step = steps.poll() ?: return
                if (step.press) { begin(step.x, step.y); return }
            }
        }
        val step = steps.peek()
        if (step != null) {
            steps.poll()
            if (step.press) advance() else extend(held, step.x, step.y, lift = true)
        } else if (x != strokeX || y != strokeY) {
            extend(held, x, y, lift = false)
        }
    }

    private fun begin(px: Float, py: Float) {
        val path = Path().apply { moveTo(px, py) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            dispatch(GestureDescription.StrokeDescription(path, 0, STEP_MS, true), px, py)
        } else {
            // Before Android 8 a stroke cannot be continued: tap where it was pressed.
            steps.clear()
            dispatch(GestureDescription.StrokeDescription(path, 0, 50), px, py)
        }
    }

    private fun extend(held: GestureDescription.StrokeDescription, px: Float, py: Float, lift: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val path = Path().apply { moveTo(strokeX, strokeY); lineTo(px, py) }
        dispatch(held.continueStroke(path, 0, STEP_MS, !lift), px, py)
    }

    private fun dispatch(next: GestureDescription.StrokeDescription, endX: Float, endY: Float) {
        val continues = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && next.willContinue()
        stroke = if (continues) next else null
        strokeX = endX
        strokeY = endY
        busy = true
        val accepted = dispatchGesture(GestureDescription.Builder().addStroke(next).build(), object : GestureResultCallback() {
            override fun onCompleted(gesture: GestureDescription?) {
                busy = false
                advance()
            }

            override fun onCancelled(gesture: GestureDescription?) {
                // The user touched the screen, or the system refused: the finger is up.
                busy = false
                stroke = null
                advance()
            }
        }, main)
        if (!accepted) {
            busy = false
            stroke = null
        }
    }

    private fun focusedField(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    private fun type(c: Char) {
        if (Character.isHighSurrogate(c)) { highSurrogate = c; return }
        val high = highSurrogate
        highSurrogate = null
        edit(if (high != null && Character.isLowSurrogate(c)) "$high$c" else c.toString(), backspace = false)
    }

    /** Replaces the selection of the focused text field, or deletes before the caret. */
    private fun edit(insert: String, backspace: Boolean) {
        val node = focusedField() ?: return
        val hint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText
        val shown = if (hint) "" else node.text?.toString().orEmpty()
        var start = node.textSelectionStart
        var end = node.textSelectionEnd
        if (start < 0 || end < 0 || start > shown.length || end > shown.length) { start = shown.length; end = shown.length }
        if (start > end) { val swap = start; start = end; end = swap }
        if (backspace && start == end) {
            if (start == 0) return
            start -= if (start >= 2 && Character.isSurrogatePair(shown[start - 2], shown[start - 1])) 2 else 1
        }
        val text = shown.substring(0, start) + insert + shown.substring(end)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
        val caret = start + insert.length
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, caret)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, caret)
        })
    }

    private fun enter() {
        val node = focusedField() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } else {
            edit("\n", backspace = false)
        }
    }

    companion object {
        /** The running service, or null while it is switched off in Settings. */
        @Volatile var instance: ControlService? = null
            private set

        /** How long each piece of a touch lasts; short enough to follow the pointer. */
        private const val STEP_MS = 30L
        private const val VK_BACK = 0x08
        private const val VK_RETURN = 0x0D
        private const val VK_ESCAPE = 0x1B
        private const val VK_LWIN = 0x5B
        private const val VK_RWIN = 0x5C
    }
}

package io.github.hientrannt.hmacviewer

/** The Rust protocol core (AndroidViewer/native). Handles are owned by [SessionActivity]. */
object NativeSession {
    init {
        System.loadLibrary("hmacviewer")
    }

    @JvmStatic external fun nativeInit(filesDir: String, deviceName: String)

    /** Starts a session in the background; 0 on failure (see [nativeLastError]). */
    @JvmStatic external fun nativeConnect(id: String, password: String, width: Int, height: Int): Long
    /** VNC (1) or RDP (2) session to [host]:[port] (0: default port); 0 if the protocol is unknown. */
    @JvmStatic external fun nativeConnectDirect(protocol: Int, host: String, port: Int, username: String,
                                                password: String, width: Int, height: Int): Long
    @JvmStatic external fun nativeLastError(): String
    /** The page of the security check UltraViewer asked for at the last registration, or null. */
    @JvmStatic external fun nativeSecurityCheckUrl(language: String): String?
    /** Keeps the check's answer (the page's HTML when [page] is set); false if there is none in it. */
    @JvmStatic external fun nativeSecurityCheckAnswer(text: String, page: Boolean): Boolean

    /**
     * Next event or null: `S:status`, `C:width:height`, `V:0|1`, `X:reason`, `M:chat`,
     * `T:0|1` (typing), `P:clipboard`, and file events with U+001F between fields:
     * `O:id␟name␟size`, `G:id␟bytes`, `D:id`, `Z:id`, `E:id␟reason`.
     */
    @JvmStatic external fun nativePoll(handle: Long): String?

    /** Copies a new frame as ARGB into [out] (width × height); false when nothing changed. */
    @JvmStatic external fun nativeCopyFrame(handle: Long, out: IntArray): Boolean

    /** Draws a new frame into [bitmap] (ARGB_8888, screen size); false when nothing changed. */
    @JvmStatic external fun nativeDrawFrame(handle: Long, bitmap: android.graphics.Bitmap): Boolean

    /** Display quality 1-100 asked of the host (30 fast, 70 sharp). */
    @JvmStatic external fun nativeSetQuality(handle: Long, quality: Int)

    @JvmStatic external fun nativePointer(handle: Long, x: Int, y: Int)
    @JvmStatic external fun nativeButton(handle: Long, button: Int, pressed: Boolean, x: Int, y: Int)
    @JvmStatic external fun nativeScroll(handle: Long, steps: Float)
    @JvmStatic external fun nativeText(handle: Long, text: String)
    /** A Windows key; [system] is set while Alt is held (WM_SYSKEYDOWN). */
    @JvmStatic external fun nativeKey(handle: Long, vk: Int, scan: Int, ch: Int, pressed: Boolean, system: Boolean)
    @JvmStatic external fun nativeSendChat(handle: Long, text: String): Boolean
    @JvmStatic external fun nativeSendTyping(handle: Long, typing: Boolean)
    @JvmStatic external fun nativeSetClipboardSharing(handle: Long, on: Boolean)
    @JvmStatic external fun nativeSendClipboard(handle: Long, text: String): Boolean
    /** `id␟name␟size`, or null (see [nativeLastError]). */
    @JvmStatic external fun nativeSendFile(handle: Long, path: String): String?
    @JvmStatic external fun nativeAcceptFile(handle: Long, id: String, path: String): Boolean
    @JvmStatic external fun nativeCancelFile(handle: Long, id: String)
    @JvmStatic external fun nativeClose(handle: Long)
}

/** Windows virtual keys with their set-1 scan codes and reported characters. */
enum class RemoteKey(val vk: Int, val scan: Int, val ch: Int = 0) {
    BACKSPACE(0x08, 0x0e, 8), TAB(0x09, 0x0f, 9), ENTER(0x0d, 0x1c, 13), ESCAPE(0x1b, 0x01, 27),
    DELETE(0x2e, 0xe053), HOME(0x24, 0xe047), END(0x23, 0xe04f), PAGE_UP(0x21, 0xe049), PAGE_DOWN(0x22, 0xe051),
    LEFT(0x25, 0xe04b), UP(0x26, 0xe048), RIGHT(0x27, 0xe04d), DOWN(0x28, 0xe050),
    WINDOWS(0x5b, 0xe05b),
}

/** A physical key as Windows sees it (set-1 scan code; E0 keys keep the prefix). */
data class WinKey(val vk: Int, val scan: Int, val text: Boolean = false, val ch: Int = 0) {
    val isModifier get() = vk in 0xa0..0xa5
    val isAlt get() = vk == 0xa4 || vk == 0xa5
    val isControl get() = vk == 0xa2 || vk == 0xa3
    /** Keys VNC/RDP send as keys; the rest go out as their text. */
    val isDirectKey get() = vk in DIRECT_KEYS

    companion object {
        val CTRL = WinKey(0xa2, 0x1d)
        val ALT = WinKey(0xa4, 0x38)
        val SHIFT = WinKey(0xa0, 0x2a)
        val WIN = WinKey(0x5b, 0xe05b)
        val V = WinKey(0x56, 0x2f, text = true)

        /** The key that types [c] on a US keyboard, whatever Shift does to it. */
        fun typing(c: Char): WinKey? {
            val events = runCatching {
                android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(charArrayOf(c))
            }.getOrNull() ?: return null
            val code = events.firstOrNull {
                it.action == android.view.KeyEvent.ACTION_DOWN && !android.view.KeyEvent.isModifierKey(it.keyCode)
            }?.keyCode ?: return null
            return of(code)?.takeIf { it.text }
        }
        private val DIRECT_KEYS = setOf(0x08, 0x09, 0x0d, 0x1b, 0x2e, 0x24, 0x23, 0x21, 0x22, 0x25, 0x26, 0x27, 0x28,
            0x5b, 0x5c, 0xa0, 0xa1, 0xa2, 0xa3, 0xa4, 0xa5, 0x2d) + (0x70..0x7b)

        private val LETTER_SCANS = intArrayOf(0x1e, 0x30, 0x2e, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26,
            0x32, 0x31, 0x18, 0x19, 0x10, 0x13, 0x1f, 0x14, 0x16, 0x2f, 0x11, 0x2d, 0x15, 0x2c)
        private val PAD_SCANS = intArrayOf(0x52, 0x4f, 0x50, 0x51, 0x4b, 0x4c, 0x4d, 0x47, 0x48, 0x49)

        /** Android hardware key codes (US positions) to Windows keys. */
        fun of(code: Int): WinKey? = when (code) {
            in android.view.KeyEvent.KEYCODE_A..android.view.KeyEvent.KEYCODE_Z -> {
                val i = code - android.view.KeyEvent.KEYCODE_A
                WinKey(0x41 + i, LETTER_SCANS[i], text = true)
            }
            android.view.KeyEvent.KEYCODE_0 -> WinKey(0x30, 0x0b, text = true)
            in android.view.KeyEvent.KEYCODE_1..android.view.KeyEvent.KEYCODE_9 -> {
                val i = code - android.view.KeyEvent.KEYCODE_1
                WinKey(0x31 + i, 0x02 + i, text = true)
            }
            in android.view.KeyEvent.KEYCODE_F1..android.view.KeyEvent.KEYCODE_F10 -> {
                val i = code - android.view.KeyEvent.KEYCODE_F1
                WinKey(0x70 + i, 0x3b + i)
            }
            in android.view.KeyEvent.KEYCODE_NUMPAD_0..android.view.KeyEvent.KEYCODE_NUMPAD_9 -> {
                val i = code - android.view.KeyEvent.KEYCODE_NUMPAD_0
                WinKey(0x60 + i, PAD_SCANS[i], text = true)
            }
            else -> TABLE[code]
        }

        private val TABLE: Map<Int, WinKey> = run {
            mapOf(
                android.view.KeyEvent.KEYCODE_ENTER to WinKey(0x0d, 0x1c, ch = 13),
                android.view.KeyEvent.KEYCODE_NUMPAD_ENTER to WinKey(0x0d, 0xe01c, ch = 13),
                android.view.KeyEvent.KEYCODE_ESCAPE to WinKey(0x1b, 0x01, ch = 27),
                android.view.KeyEvent.KEYCODE_DEL to WinKey(0x08, 0x0e, ch = 8),
                android.view.KeyEvent.KEYCODE_FORWARD_DEL to WinKey(0x2e, 0xe053),
                android.view.KeyEvent.KEYCODE_TAB to WinKey(0x09, 0x0f, ch = 9),
                android.view.KeyEvent.KEYCODE_SPACE to WinKey(0x20, 0x39, text = true),
                android.view.KeyEvent.KEYCODE_MINUS to WinKey(0xbd, 0x0c, text = true),
                android.view.KeyEvent.KEYCODE_EQUALS to WinKey(0xbb, 0x0d, text = true),
                android.view.KeyEvent.KEYCODE_LEFT_BRACKET to WinKey(0xdb, 0x1a, text = true),
                android.view.KeyEvent.KEYCODE_RIGHT_BRACKET to WinKey(0xdd, 0x1b, text = true),
                android.view.KeyEvent.KEYCODE_BACKSLASH to WinKey(0xdc, 0x2b, text = true),
                android.view.KeyEvent.KEYCODE_SEMICOLON to WinKey(0xba, 0x27, text = true),
                android.view.KeyEvent.KEYCODE_APOSTROPHE to WinKey(0xde, 0x28, text = true),
                android.view.KeyEvent.KEYCODE_GRAVE to WinKey(0xc0, 0x29, text = true),
                android.view.KeyEvent.KEYCODE_COMMA to WinKey(0xbc, 0x33, text = true),
                android.view.KeyEvent.KEYCODE_PERIOD to WinKey(0xbe, 0x34, text = true),
                android.view.KeyEvent.KEYCODE_SLASH to WinKey(0xbf, 0x35, text = true),
                android.view.KeyEvent.KEYCODE_CAPS_LOCK to WinKey(0x14, 0x3a),
                android.view.KeyEvent.KEYCODE_F11 to WinKey(0x7a, 0x57),
                android.view.KeyEvent.KEYCODE_F12 to WinKey(0x7b, 0x58),
                android.view.KeyEvent.KEYCODE_SYSRQ to WinKey(0x2c, 0xe037),
                android.view.KeyEvent.KEYCODE_SCROLL_LOCK to WinKey(0x91, 0x46),
                android.view.KeyEvent.KEYCODE_BREAK to WinKey(0x13, 0x45),
                android.view.KeyEvent.KEYCODE_INSERT to WinKey(0x2d, 0xe052),
                android.view.KeyEvent.KEYCODE_MOVE_HOME to WinKey(0x24, 0xe047),
                android.view.KeyEvent.KEYCODE_PAGE_UP to WinKey(0x21, 0xe049),
                android.view.KeyEvent.KEYCODE_MOVE_END to WinKey(0x23, 0xe04f),
                android.view.KeyEvent.KEYCODE_PAGE_DOWN to WinKey(0x22, 0xe051),
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT to WinKey(0x27, 0xe04d),
                android.view.KeyEvent.KEYCODE_DPAD_LEFT to WinKey(0x25, 0xe04b),
                android.view.KeyEvent.KEYCODE_DPAD_DOWN to WinKey(0x28, 0xe050),
                android.view.KeyEvent.KEYCODE_DPAD_UP to WinKey(0x26, 0xe048),
                android.view.KeyEvent.KEYCODE_NUM_LOCK to WinKey(0x90, 0x45),
                android.view.KeyEvent.KEYCODE_NUMPAD_DIVIDE to WinKey(0x6f, 0xe035, text = true),
                android.view.KeyEvent.KEYCODE_NUMPAD_MULTIPLY to WinKey(0x6a, 0x37, text = true),
                android.view.KeyEvent.KEYCODE_NUMPAD_SUBTRACT to WinKey(0x6d, 0x4a, text = true),
                android.view.KeyEvent.KEYCODE_NUMPAD_ADD to WinKey(0x6b, 0x4e, text = true),
                android.view.KeyEvent.KEYCODE_NUMPAD_DOT to WinKey(0x6e, 0x53, text = true),
                android.view.KeyEvent.KEYCODE_CTRL_LEFT to CTRL,
                android.view.KeyEvent.KEYCODE_CTRL_RIGHT to WinKey(0xa3, 0xe01d),
                android.view.KeyEvent.KEYCODE_SHIFT_LEFT to WinKey(0xa0, 0x2a),
                android.view.KeyEvent.KEYCODE_SHIFT_RIGHT to WinKey(0xa1, 0x36),
                android.view.KeyEvent.KEYCODE_ALT_LEFT to WinKey(0xa4, 0x38),
                android.view.KeyEvent.KEYCODE_ALT_RIGHT to WinKey(0xa5, 0xe038),
                android.view.KeyEvent.KEYCODE_META_LEFT to WinKey(0x5b, 0xe05b),
                android.view.KeyEvent.KEYCODE_META_RIGHT to WinKey(0x5c, 0xe05c),
            )
        }
    }
}

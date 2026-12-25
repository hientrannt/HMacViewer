package io.github.hientrannt.hmacviewer

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.ScrollView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** One remote session: full screen, landscape, with a small floating toolbar. */
class SessionActivity : Activity(), RemoteInputSink {
    private var handle = 0L
    // Input is written to the socket in order, off the UI thread.
    private val sender: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var screen: RemoteScreenView
    private lateinit var status: TextView
    private lateinit var toolbar: LinearLayout
    // Keys a phone's keyboard lacks, shown with it (see buildKeyBar).
    private lateinit var keyBar: View
    private val modifierButtons = LinkedHashMap<WinKey, Button>()
    /** Modifiers that go with the next key; those also in [lockedModifiers] stay on after it. */
    private val armedModifiers = LinkedHashSet<WinKey>()
    private val lockedModifiers = HashSet<WinKey>()
    private var keyboardHeight = 0
    private var frameBitmap: Bitmap? = null
    private var ended = false
    private var zoomedOnce = false
    private var sharpImage = false
    private var directSession = false
    // Only the newest pointer position waits to be sent; older moves are dropped.
    private val pendingPointer = AtomicReference<Pair<Int, Int>?>(null)
    // File copies run here so input never waits behind them.
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var connected = false
    private var protocolCode = Protocol.ULTRAVIEWER.code

    // Chat and files (UltraViewer).
    private data class ChatLine(val text: String, val outgoing: Boolean, val transferId: String? = null)
    private class Transfer(val name: String, val size: Long, val outgoing: Boolean, val temp: File?) {
        var bytes = 0L
        var state = 0 // 0 waiting, 1 moving, 2 done, 3 canceled, 4 failed
        var detail = ""
        var saved: Uri? = null
    }
    private val chatLog = ArrayList<ChatLine>()
    private val transfers = HashMap<String, Transfer>()
    private var unread = 0
    private var peerTyping = false
    private lateinit var chatButton: Button
    private var chatDialog: AlertDialog? = null
    private var chatList: LinearLayout? = null
    private var chatScroll: ScrollView? = null
    private var lastChatRender = 0L

    // Clipboard: the other computer's copies land here; this phone's copies go there.
    private val clipboard by lazy { getSystemService(CLIPBOARD_SERVICE) as ClipboardManager }
    private var shareClipboard = true
    /** Text last synced either way, so a copy is not echoed back. */
    private var lastClip: String? = null
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { syncClipboardToRemote() }

    private val tick = object : Runnable {
        override fun run() {
            if (handle == 0L) return
            pollEvents()
            val bitmap = frameBitmap
            if (handle != 0L && bitmap != null && NativeSession.nativeDrawFrame(handle, bitmap)) {
                status.visibility = View.GONE
                screen.invalidate()
            }
            screen.postOnAnimation(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Draw under the camera cutout too, so the remote screen uses every pixel.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val dp = resources.displayMetrics.density
        screen = RemoteScreenView(this, this)
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            text = getString(R.string.connecting)
        }
        toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xB0202030.toInt())
            setPadding((4 * dp).toInt(), 0, (4 * dp).toInt(), 0)
        }
        fun tool(label: String, action: () -> Unit) = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label; setTextColor(Color.WHITE); isAllCaps = false; minWidth = 0; minimumWidth = 0
            setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), 0)
            setOnClickListener { action() }
            toolbar.addView(this)
        }
        tool("⌨ " + getString(R.string.keyboard)) { toggleKeyboard() }
        lateinit var modeButton: Button
        modeButton = tool(getString(R.string.mode_touchpad)) {
            screen.touchpadMode = !screen.touchpadMode
            modeButton.text = getString(if (screen.touchpadMode) R.string.mode_touchpad else R.string.mode_direct)
        }
        val prefs = getSharedPreferences("session", MODE_PRIVATE)
        screen.fillScreen = prefs.getBoolean("fillScreen", true)
        fun fillLabel() = getString(if (screen.fillScreen) R.string.fill_screen else R.string.fit_screen)
        lateinit var fillButton: Button
        fillButton = tool(fillLabel()) {
            screen.fillScreen = !screen.fillScreen
            prefs.edit().putBoolean("fillScreen", screen.fillScreen).apply()
            fillButton.text = fillLabel()
        }
        tool("🔍 " + getString(R.string.zoom)) { screen.zoom = if (screen.zoom > 1.05f) 1f else 2.5f }
        protocolCode = intent.getIntExtra(EXTRA_PROTOCOL, Protocol.ULTRAVIEWER.code)
        val ultra = protocolCode == Protocol.ULTRAVIEWER.code
        chatButton = tool("💬 " + getString(R.string.chat)) { openChat() }
        val fileButton = tool("📎 " + getString(R.string.send_file)) { pickFiles() }
        if (!ultra) { chatButton.visibility = View.GONE; fileButton.visibility = View.GONE }
        tool("📋 " + getString(R.string.paste_on_computer)) { pasteOnComputer() }
        shareClipboard = prefs.getBoolean("shareClipboard", true)
        fun clipLabel() = getString(if (shareClipboard) R.string.clipboard_sync_on else R.string.clipboard_sync_off)
        lateinit var clipButton: Button
        clipButton = tool(clipLabel()) {
            shareClipboard = !shareClipboard
            prefs.edit().putBoolean("shareClipboard", shareClipboard).apply()
            clipButton.text = clipLabel()
            val on = shareClipboard
            onSender { NativeSession.nativeSetClipboardSharing(it, on) }
            if (on) syncClipboardToRemote()
        }
        // RDP has no clipboard channel yet; Paste types the text there instead.
        if (protocolCode == Protocol.RDP.code) clipButton.visibility = View.GONE
        lateinit var qualityButton: Button
        qualityButton = tool(getString(R.string.quality_fast)) {
            sharpImage = !sharpImage
            qualityButton.text = getString(if (sharpImage) R.string.quality_sharp else R.string.quality_fast)
            onSender { NativeSession.nativeSetQuality(it, if (sharpImage) 70 else 30) }
        }
        // VNC and RDP pick their own image quality.
        if (intent.getIntExtra(EXTRA_PROTOCOL, Protocol.ULTRAVIEWER.code) != Protocol.ULTRAVIEWER.code) {
            qualityButton.visibility = View.GONE
        }
        tool("Esc") { key(RemoteKey.ESCAPE) }
        tool("Tab") { key(RemoteKey.TAB) }
        tool("⊞ Win") { key(RemoteKey.WINDOWS) }
        tool("←") { key(RemoteKey.LEFT) }
        tool("→") { key(RemoteKey.RIGHT) }
        tool("↑") { key(RemoteKey.UP) }
        tool("↓") { key(RemoteKey.DOWN) }
        tool("✕ " + getString(R.string.disconnect)) { confirmDisconnect() }
        val handleButton = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "⋯"; setTextColor(Color.WHITE); textSize = 20f; setBackgroundColor(0x80202030.toInt())
            setOnClickListener { toolbar.visibility = if (toolbar.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        }
        keyBar = buildKeyBar()
        setContentView(FrameLayout(this).apply {
            addView(screen)
            addView(status, FrameLayout.LayoutParams(-1, -1))
            addView(keyBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            // The toolbar scrolls sideways when it is wider than the screen.
            addView(android.widget.HorizontalScrollView(this@SessionActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(toolbar)
            }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                rightMargin = (48 * dp).toInt()
            })
            addView(handleButton, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        })
        enterImmersive()
        watchKeyboard()
        screen.requestFocus()
        clipboard.addPrimaryClipChangedListener(clipListener)
        Toast.makeText(this, R.string.help, Toast.LENGTH_LONG).show()

        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        val password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
        val protocol = intent.getIntExtra(EXTRA_PROTOCOL, Protocol.ULTRAVIEWER.code)
        directSession = protocol != Protocol.ULTRAVIEWER.code
        val metrics = resources.displayMetrics
        val (w, h) = max(metrics.widthPixels, metrics.heightPixels) to min(metrics.widthPixels, metrics.heightPixels)
        handle = if (!directSession) {
            NativeSession.nativeConnect(id, password, w, h)
        } else {
            // "host:port" or just "host" (the protocol's default port).
            val (host, port) = splitHostPort(id)
            NativeSession.nativeConnectDirect(protocol, host, port, intent.getStringExtra(EXTRA_USER).orEmpty(), password, w, h)
        }
        if (handle == 0L) {
            if (!offerSecurityCheck()) showEnded(NativeSession.nativeLastError())
        } else {
            screen.postOnAnimation(tick)
        }
    }

    private fun max(a: Int, b: Int) = if (a > b) a else b
    private fun min(a: Int, b: Int) = if (a < b) a else b

    private fun pollEvents() {
        while (handle != 0L) {
            val event = NativeSession.nativePoll(handle) ?: return
            val body = event.substring(2)
            when (event[0]) {
                'S' -> status.text = body
                'C' -> {
                    val (w, h) = body.split(':').map { it.toInt() }
                    if (frameBitmap?.width != w || frameBitmap?.height != h) {
                        frameBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        screen.bitmap = frameBitmap
                    }
                    if (!connected) {
                        connected = true
                        val on = shareClipboard
                        onSender { NativeSession.nativeSetClipboardSharing(it, on) }
                    }
                    // On a phone a whole desktop is tiny: start zoomed in around the cursor.
                    if (!zoomedOnce && !screen.fillScreen && resources.configuration.smallestScreenWidthDp < 600) {
                        zoomedOnce = true
                        screen.zoom = 2f
                    }
                }
                'V' -> if (body == "1") Toast.makeText(this, R.string.view_only, Toast.LENGTH_LONG).show()
                'X' -> { closeSession(); if (!offerSecurityCheck()) showEnded(body); return }
                'M' -> receiveChat(body)
                'T' -> { peerTyping = body == "1"; renderChat() }
                'P' -> receiveClipboard(body)
                'O' -> body.split(SEP).let { if (it.size >= 3) offerReceived(it[0], it[1], it[2].toLongOrNull() ?: 0L) }
                'G' -> body.split(SEP).let { p ->
                    transfers[p[0]]?.let { t ->
                        t.bytes = p.getOrNull(1)?.toLongOrNull() ?: t.bytes
                        if (t.state == 0) t.state = 1
                        renderChat(throttle = true)
                    }
                }
                'D' -> transferDone(body)
                'Z' -> transfers[body]?.let { it.state = 3; it.temp?.delete(); renderChat() }
                'E' -> body.split(SEP).let { p ->
                    transfers[p[0]]?.let { it.state = 4; it.detail = p.getOrElse(1) { "" }; it.temp?.delete(); renderChat() }
                }
            }
        }
    }

    private fun enterImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    // Folding or unfolding keeps the session (see configChanges in the
    // manifest); hide the system bars again on the new screen.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enterImmersive()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersive()
            // Android only lets the focused app read the clipboard: pick up
            // what was copied in another app (or the other half of a Fold).
            syncClipboardToRemote()
        }
    }

    override fun onPause() {
        screen.releaseAll()
        super.onPause()
    }

    private fun toggleKeyboard() {
        val ime = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        screen.requestFocus()
        @Suppress("DEPRECATION")
        ime.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
        // Before Android 11 the app is not told where the keyboard is: the
        // key bar then follows this button and sits at the top.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            keyBar.visibility = if (keyBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
    }

    /**
     * The row of keys a phone's keyboard does not have. Ctrl, Alt, Shift and
     * Win wait for the next key (a second tap takes them back, a long press
     * keeps them on); the rest are pressed at once.
     */
    private fun buildKeyBar(): View {
        val dp = resources.displayMetrics.density
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(label: String) = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label; setTextColor(Color.WHITE); isAllCaps = false; textSize = 15f
            minWidth = (44 * dp).toInt(); minimumWidth = (44 * dp).toInt(); minHeight = 0; minimumHeight = (40 * dp).toInt()
            setPadding((10 * dp).toInt(), 0, (10 * dp).toInt(), 0)
            row.addView(this)
        }
        fun modifier(label: String, key: WinKey) = button(label).apply {
            modifierButtons[key] = this
            setOnClickListener {
                if (!armedModifiers.remove(key)) armedModifiers.add(key)
                lockedModifiers.remove(key)
                showModifiers()
            }
            setOnLongClickListener {
                armedModifiers.add(key); lockedModifiers.add(key)
                showModifiers()
                true
            }
        }
        fun key(label: String, key: WinKey) = button(label).setOnClickListener { chord(key) }
        key("Esc", WinKey(0x1b, 0x01, ch = 27))
        key("Tab", WinKey(0x09, 0x0f, ch = 9))
        modifier("Ctrl", WinKey.CTRL)
        modifier("Alt", WinKey.ALT)
        modifier("Shift", WinKey.SHIFT)
        modifier("Win", WinKey.WIN)
        key("←", WinKey(0x25, 0xe04b)); key("↓", WinKey(0x28, 0xe050))
        key("↑", WinKey(0x26, 0xe048)); key("→", WinKey(0x27, 0xe04d))
        key("Del", WinKey(0x2e, 0xe053))
        key("Home", WinKey(0x24, 0xe047)); key("End", WinKey(0x23, 0xe04f))
        key("PgUp", WinKey(0x21, 0xe049)); key("PgDn", WinKey(0x22, 0xe051))
        val functionScans = intArrayOf(0x3b, 0x3c, 0x3d, 0x3e, 0x3f, 0x40, 0x41, 0x42, 0x43, 0x44, 0x57, 0x58)
        for (i in 0 until 12) key("F${i + 1}", WinKey(0x70 + i, functionScans[i]))
        return android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(0xE0202030.toInt())
            visibility = View.GONE
            addView(row)
        }
    }

    private fun showModifiers() {
        for ((key, button) in modifierButtons) {
            button.setBackgroundColor(when {
                key in lockedModifiers -> 0xFF1F6FEB.toInt()
                key in armedModifiers -> 0x991F6FEB.toInt()
                else -> Color.TRANSPARENT
            })
        }
    }

    /** Presses [key] with the waiting modifiers held around it, then lets go of those not kept on. */
    private fun chord(key: WinKey, text: String? = null) {
        val modifiers = armedModifiers.toList()
        val shortcut = modifiers.any { it != WinKey.SHIFT }
        val system = modifiers.any { it.isAlt }
        for (m in modifiers) hardwareKey(m, true, null, 0, m.isAlt)
        val ch = if (shortcut) 0 else key.ch
        hardwareKey(key, true, text, ch, system)
        hardwareKey(key, false, null, ch, system)
        for (m in modifiers.reversed()) hardwareKey(m, false, null, 0, m.isAlt)
        armedModifiers.retainAll(lockedModifiers)
        showModifiers()
    }

    /**
     * Keeps the key bar on top of the on-screen keyboard and the remote cursor
     * above both. Android reports the keyboard's height from version 11 on.
     */
    private fun watchKeyboard() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            (keyBar.layoutParams as FrameLayout.LayoutParams).apply {
                gravity = Gravity.TOP
                topMargin = (48 * resources.displayMetrics.density).toInt()
            }
            return
        }
        @Suppress("DEPRECATION")
        window.setDecorFitsSystemWindows(false)
        window.decorView.setOnApplyWindowInsetsListener { view, insets ->
            val shown = insets.isVisible(WindowInsets.Type.ime())
            keyboardHeight = if (shown) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
            keyBar.visibility = if (shown) View.VISIBLE else View.GONE
            (keyBar.layoutParams as FrameLayout.LayoutParams).bottomMargin = keyboardHeight
            keyBar.requestLayout()
            // The bar is measured after this pass; its height is known by the next frame.
            keyBar.post { screen.bottomInset = if (shown) keyboardHeight + keyBar.height else 0 }
            view.onApplyWindowInsets(insets)
        }
    }

    private fun confirmDisconnect() {
        AlertDialog.Builder(this)
            .setMessage(R.string.disconnect_question)
            .setPositiveButton(R.string.disconnect) { _, _ -> closeSession(); finish() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    @Deprecated("Back confirms disconnecting")
    override fun onBackPressed() = confirmDisconnect()

    /**
     * UltraViewer can answer the registration with a security check instead of
     * an ID. Shows it and connects again once it is passed; false if none is open.
     */
    private fun offerSecurityCheck(): Boolean {
        if (directSession || ended || isFinishing) return false
        val language = if (resources.configuration.locales[0].language == "vi") "vi" else "en"
        val url = NativeSession.nativeSecurityCheckUrl(language) ?: return false
        ended = true
        SecurityCheckDialog(this, url) { passed -> if (passed) recreate() else finish() }.show()
        return true
    }

    private fun showEnded(reason: String) {
        if (ended || isFinishing) return
        ended = true
        AlertDialog.Builder(this)
            .setTitle(R.string.session_ended)
            .setMessage(reason)
            .setCancelable(false)
            .setPositiveButton(R.string.ok) { _, _ -> finish() }
            .show()
    }

    private fun closeSession() {
        val h = handle
        if (h == 0L) return
        handle = 0L
        sender.execute { NativeSession.nativeClose(h) }
    }

    override fun onDestroy() {
        clipboard.removePrimaryClipChangedListener(clipListener)
        closeSession()
        sender.shutdown()
        io.shutdown()
        chatDialog?.dismiss()
        super.onDestroy()
    }

    private fun onSender(block: (Long) -> Unit) {
        val h = handle
        if (h != 0L) sender.execute { block(h) }
    }

    override fun pointer(x: Int, y: Int) {
        if (pendingPointer.getAndSet(x to y) == null) {
            onSender { h -> pendingPointer.getAndSet(null)?.let { (px, py) -> NativeSession.nativePointer(h, px, py) } }
        }
    }
    override fun button(button: Int, pressed: Boolean, x: Int, y: Int) =
        onSender { NativeSession.nativeButton(it, button, pressed, x, y) }
    override fun scroll(steps: Float) = onSender { NativeSession.nativeScroll(it, steps) }
    override fun text(text: String) {
        // With Ctrl, Alt, Shift or Win waiting, a typed character is that key's shortcut.
        val shortcutKey = if (armedModifiers.isEmpty() || text.length != 1) null else WinKey.typing(text[0])
        if (shortcutKey == null) return onSender { NativeSession.nativeText(it, text) }
        chord(shortcutKey, text.lowercase())
        // The character was not typed: the keyboard must not edit it later.
        screen.restartInput()
    }
    override fun key(key: RemoteKey) {
        if (armedModifiers.isNotEmpty()) return chord(WinKey(key.vk, key.scan, ch = key.ch))
        onSender {
            NativeSession.nativeKey(it, key.vk, key.scan, key.ch, true, false)
            NativeSession.nativeKey(it, key.vk, key.scan, key.ch, false, false)
        }
    }
    override fun hardwareKey(key: WinKey, down: Boolean, text: String?, ch: Int, system: Boolean) = onSender { h ->
        if (directSession) {
            if (key.isDirectKey) NativeSession.nativeKey(h, key.vk, key.scan, 0, down, false)
            else if (down && !text.isNullOrEmpty()) NativeSession.nativeText(h, text)
        } else {
            NativeSession.nativeKey(h, key.vk, key.scan, ch, down, system)
        }
    }

    // MARK: Clipboard

    private fun clipText(): String? = runCatching {
        clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
    }.getOrNull()

    private fun syncClipboardToRemote() {
        if (!shareClipboard || !connected || handle == 0L || protocolCode == Protocol.RDP.code) return
        val text = clipText() ?: return
        if (text.isEmpty() || text == lastClip) return
        lastClip = text
        onSender { NativeSession.nativeSendClipboard(it, text) }
    }

    private fun receiveClipboard(text: String) {
        if (!shareClipboard || text.isEmpty() || text == lastClip) return
        lastClip = text
        clipboard.setPrimaryClip(ClipData.newPlainText("HRemote", text))
        // Android 13+ shows its own "copied" confirmation.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.clipboard_from_computer, Toast.LENGTH_SHORT).show()
    }

    /** Puts this phone's copied text on the computer and presses Ctrl+V there. */
    private fun pasteOnComputer() {
        val text = clipText()
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        lastClip = text
        val rdp = protocolCode == Protocol.RDP.code
        onSender { h ->
            if (rdp) { NativeSession.nativeText(h, text); return@onSender }
            NativeSession.nativeSendClipboard(h, text)
            // Let the computer take the clipboard before Ctrl+V reads it.
            Thread.sleep(150)
            if (directSession) {
                NativeSession.nativeKey(h, WinKey.CTRL.vk, WinKey.CTRL.scan, 0, true, false)
                NativeSession.nativeText(h, "v")
                NativeSession.nativeKey(h, WinKey.CTRL.vk, WinKey.CTRL.scan, 0, false, false)
            } else {
                for ((k, down) in listOf(WinKey.CTRL to true, WinKey.V to true, WinKey.V to false, WinKey.CTRL to false)) {
                    NativeSession.nativeKey(h, k.vk, k.scan, 0, down, false)
                }
            }
        }
    }

    // MARK: Chat

    private fun receiveChat(text: String) {
        peerTyping = false
        chatLog.add(ChatLine(text, false))
        if (chatDialog == null) {
            unread++
            updateChatButton()
            Toast.makeText(this, getString(R.string.chat_new, text), Toast.LENGTH_LONG).show()
        }
        renderChat()
    }

    private fun updateChatButton() {
        chatButton.text = "💬 " + getString(R.string.chat) + if (unread > 0) " ($unread)" else ""
    }

    private fun openChat() {
        unread = 0
        updateChatButton()
        val dp = resources.displayMetrics.density
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0) }
        val scroll = ScrollView(this).apply { addView(list) }
        val input = EditText(this).apply {
            hint = getString(R.string.message_hint); isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_SEND
        }
        fun send() {
            val text = input.text.toString().trim()
            if (text.isEmpty()) return
            input.text.clear()
            onSender { h ->
                val ok = NativeSession.nativeSendChat(h, text)
                main.post {
                    if (ok) { chatLog.add(ChatLine(text, true)); renderChat() }
                    else Toast.makeText(this, R.string.chat_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
        input.setOnEditorActionListener { _, action, _ -> (action == EditorInfo.IME_ACTION_SEND).also { if (it) send() } }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(Button(this@SessionActivity, null, android.R.attr.borderlessButtonStyle).apply {
                text = "📎"; textSize = 20f; minWidth = 0; minimumWidth = 0; setOnClickListener { pickFiles() }
            })
            addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            addView(Button(this@SessionActivity).apply { text = getString(R.string.send); setOnClickListener { send() } })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.45f).toInt()))
            addView(row, LinearLayout.LayoutParams(-1, -2))
            setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), 0)
        }
        chatList = list
        chatScroll = scroll
        chatDialog = AlertDialog.Builder(this)
            .setTitle(R.string.chat_title)
            .setView(root)
            .setNegativeButton(R.string.close, null)
            .setOnDismissListener {
                chatDialog = null; chatList = null; chatScroll = null
                screen.requestFocus(); enterImmersive()
            }
            .show()
        renderChat()
    }

    private fun renderChat(throttle: Boolean = false) {
        val list = chatList ?: return
        val now = System.currentTimeMillis()
        if (throttle && now - lastChatRender < 200) return
        lastChatRender = now
        val dp = resources.displayMetrics.density
        list.removeAllViews()
        if (chatLog.isEmpty()) {
            list.addView(TextView(this).apply { text = getString(R.string.chat_empty); setTextColor(Color.GRAY) })
        }
        for (line in chatLog) {
            val transfer = line.transferId?.let { transfers[it] }
            val view = TextView(this).apply {
                textSize = 16f
                setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
                setTextIsSelectable(transfer == null)
                background = GradientDrawable().apply {
                    cornerRadius = 14 * dp
                    setColor(if (line.outgoing) 0xFF2F6FED.toInt() else 0xFFE8E8EE.toInt())
                }
                setTextColor(if (line.outgoing) Color.WHITE else Color.BLACK)
                text = if (transfer == null) line.text else describe(transfer)
                if (transfer != null) setOnClickListener { transferTapped(line.transferId!!, transfer) }
            }
            list.addView(view, LinearLayout.LayoutParams(-2, -2).apply {
                gravity = if (line.outgoing) Gravity.END else Gravity.START
                topMargin = (6 * dp).toInt()
            })
        }
        if (peerTyping) list.addView(TextView(this).apply { text = getString(R.string.typing); setTextColor(Color.GRAY) })
        chatScroll?.post { chatScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun describe(t: Transfer): String {
        val size = Formatter.formatShortFileSize(this, t.size)
        val status = when (t.state) {
            0 -> getString(R.string.file_waiting)
            1 -> "${Formatter.formatShortFileSize(this, t.bytes)} / $size" +
                if (t.size > 0) " (${(t.bytes * 100 / t.size).coerceIn(0, 100)}%) · ✕" else ""
            2 -> if (t.outgoing) getString(R.string.file_sent_status) else getString(R.string.file_saved_status)
            3 -> getString(R.string.file_canceled)
            else -> getString(R.string.file_failed) + if (t.detail.isNotEmpty()) ": ${t.detail}" else ""
        }
        return (if (t.outgoing) "⬆ " else "⬇ ") + t.name + "\n" + (if (t.state == 2) "$size · " else "") + status
    }

    private fun transferTapped(id: String, t: Transfer) {
        when {
            t.state <= 1 -> AlertDialog.Builder(this)
                .setMessage(getString(R.string.file_cancel_question, t.name))
                .setPositiveButton(R.string.file_cancel) { _, _ ->
                    t.state = 3; renderChat()
                    onSender { NativeSession.nativeCancelFile(it, id) }
                }
                .setNegativeButton(R.string.close, null).show()
            t.state == 2 && t.saved != null -> runCatching {
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(t.saved, contentResolver.getType(t.saved!!))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }.onFailure { Toast.makeText(this, R.string.file_no_app, Toast.LENGTH_SHORT).show() }
        }
    }

    // MARK: Files

    private fun pickFiles() {
        if (!connected) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        @Suppress("DEPRECATION")
        startActivityForResult(intent, PICK_FILES)
    }

    @Deprecated("Activity result for the file picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_FILES || resultCode != RESULT_OK || data == null) return
        val uris = data.clipData?.let { clips -> (0 until clips.itemCount).map { clips.getItemAt(it).uri } }
            ?: listOfNotNull(data.data)
        for (uri in uris) sendFile(uri)
    }

    private fun displayName(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: (uri.lastPathSegment?.substringAfterLast('/') ?: "file")

    /** Copies the picked file into the cache (the transfer reads it part by part), then offers it. */
    private fun sendFile(uri: Uri) {
        val name = displayName(uri).replace('/', '_')
        io.execute {
            val folder = File(cacheDir, "outgoing/${UUID.randomUUID()}").apply { mkdirs() }
            val copy = File(folder, name)
            val ok = runCatching {
                contentResolver.openInputStream(uri)!!.use { input -> copy.outputStream().use { input.copyTo(it) } }
            }.isSuccess
            if (!ok) {
                main.post { Toast.makeText(this, R.string.file_read_failed, Toast.LENGTH_SHORT).show() }
                return@execute
            }
            onSender { h ->
                val offer = NativeSession.nativeSendFile(h, copy.absolutePath)
                main.post {
                    if (offer == null) {
                        Toast.makeText(this, R.string.file_send_failed, Toast.LENGTH_SHORT).show()
                        return@post
                    }
                    val p = offer.split(SEP)
                    val t = Transfer(p.getOrElse(1) { name }, p.getOrNull(2)?.toLongOrNull() ?: copy.length(), true, copy)
                    transfers[p[0]] = t
                    chatLog.add(ChatLine(t.name, true, p[0]))
                    renderChat()
                    Toast.makeText(this, getString(R.string.file_waiting_named, t.name), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun offerReceived(id: String, name: String, size: Long) {
        AlertDialog.Builder(this)
            .setTitle(R.string.receive_file_title)
            .setMessage(getString(R.string.receive_file_message, name, Formatter.formatShortFileSize(this, size)))
            .setCancelable(false)
            .setPositiveButton(R.string.receive) { _, _ ->
                val folder = File(cacheDir, "incoming/${UUID.randomUUID()}").apply { mkdirs() }
                val safe = name.replace('/', '_').replace('\\', '_').ifBlank { "file" }
                val temp = File(folder, safe)
                val t = Transfer(name, size, false, temp).apply { state = 1 }
                transfers[id] = t
                chatLog.add(ChatLine(name, false, id))
                renderChat()
                onSender { h ->
                    if (!NativeSession.nativeAcceptFile(h, id, temp.absolutePath)) {
                        val reason = NativeSession.nativeLastError()
                        main.post { t.state = 4; t.detail = reason; renderChat() }
                    }
                }
            }
            .setNegativeButton(R.string.decline) { _, _ -> onSender { NativeSession.nativeCancelFile(it, id) } }
            .show()
    }

    private fun transferDone(id: String) {
        val t = transfers[id] ?: return
        t.bytes = t.size
        if (t.outgoing) {
            t.state = 2
            t.temp?.parentFile?.deleteRecursively()
            Toast.makeText(this, getString(R.string.file_sent, t.name), Toast.LENGTH_SHORT).show()
            renderChat()
            return
        }
        val temp = t.temp ?: return
        io.execute {
            val uri = runCatching { saveToDownloads(temp, t.name) }.getOrNull()
            temp.parentFile?.deleteRecursively()
            main.post {
                t.state = if (uri != null) 2 else 4
                t.saved = uri
                if (uri == null) t.detail = getString(R.string.file_save_failed)
                renderChat()
                Toast.makeText(this, if (uri != null) getString(R.string.file_saved, t.name) else t.detail,
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Download/HRemote on Android 10+, the app's own Download folder before. */
    private fun saveToDownloads(source: File, name: String): Uri? {
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HRemote")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            contentResolver.openOutputStream(uri)!!.use { out -> source.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return uri
        }
        val folder = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return null
        val target = File(folder, name)
        source.copyTo(target, overwrite = true)
        return Uri.fromFile(target)
    }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_PROTOCOL = "protocol"
        const val EXTRA_USER = "user"
        private const val PICK_FILES = 41
        private const val SEP = '\u001f'

        /** Splits "host:port" (or "[v6]:port"); 0 means the protocol's default port. */
        fun splitHostPort(text: String): Pair<String, Int> {
            val t = text.trim()
            if (t.startsWith("[")) {
                val end = t.indexOf(']')
                if (end > 0) return t.substring(1, end) to (t.substring(end + 1).removePrefix(":").toIntOrNull() ?: 0)
            }
            val colon = t.lastIndexOf(':')
            if (colon > 0 && t.indexOf(':') == colon) return t.substring(0, colon) to (t.substring(colon + 1).toIntOrNull() ?: 0)
            return t to 0
        }
    }
}

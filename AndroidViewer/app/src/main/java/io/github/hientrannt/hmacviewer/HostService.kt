package io.github.hientrannt.hmacviewer

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import kotlin.concurrent.thread

/**
 * Shares this phone with another device: captures the screen for the Rust
 * host ([NativeHost]) and performs the input it hands back through
 * [ControlService]. It runs in the foreground, with a notification, for as
 * long as the phone is shared.
 */
@android.annotation.TargetApi(Build.VERSION_CODES.O)
class HostService : Service() {
    /** What the screens show; changed on the main thread only. */
    data class State(
        val running: Boolean = false,
        val id: String = "",
        val password: String = "",
        val status: String = "",
        /** Viewer ID and name of a connection waiting for an answer. */
        val request: Pair<String, String>? = null,
        /** ID of the connected viewer. */
        val viewer: String? = null,
        /** Why sharing stopped by itself, once. */
        val failure: String? = null,
    )

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    @Volatile private var alive = false
    @Volatile private var scaleX = 1f
    @Volatile private var scaleY = 1f
    private var lastFrame = 0L

    private val poll = object : Runnable {
        override fun run() {
            if (!alive) return
            pollEvents()
            main.postDelayed(this, 250)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ANSWER -> answer(intent.getStringExtra(EXTRA_ANSWER).orEmpty())
            ACTION_STOP -> NativeHost.nativeStop()
            ACTION_START -> start(intent)
        }
        if (!alive) stopSelf()
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        if (alive) return
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null) return
        notifications().createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.host_title), NotificationManager.IMPORTANCE_HIGH))
        // Android requires the foreground notification before the projection is taken.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTE_SHARING, sharingNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTE_SHARING, sharingNotification())
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val taken = runCatching { manager.getMediaProjection(intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED), data) }.getOrNull()
        if (taken == null) {
            fail(getString(R.string.host_capture_failed))
            return
        }
        alive = true
        projection = taken
        taken.registerCallback(object : MediaProjection.Callback() {
            // The user ended screen sharing from the system UI.
            override fun onStop() = NativeHost.nativeStop()
        }, main)
        captureThread = HandlerThread("host-capture").also { it.start(); captureHandler = Handler(it.looper) }
        if (!capture()) {
            fail(getString(R.string.host_capture_failed))
            return
        }
        NativeSession.nativeInit(filesDir.absolutePath, "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        NativeHost.nativeStart()
        state = State(running = true, status = getString(R.string.host_starting))
        listener?.invoke()
        thread(name = "host-input") {
            while (alive) NativeHost.nativeNextInput(500)?.let(::perform)
        }
        main.post(poll)
    }

    /** Points the projection at a reader of the screen's current shape. */
    private fun capture(): Boolean {
        val size = Point()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealSize(size)
        if (size.x <= 0 || size.y <= 0) return false
        // Half-size frames are plenty for a phone and keep the stream light.
        val scale = minOf(1f, MAX_SIDE / maxOf(size.x, size.y).toFloat())
        val width = ((size.x * scale).toInt() and 1.inv()).coerceAtLeast(2)
        val height = ((size.y * scale).toInt() and 1.inv()).coerceAtLeast(2)
        val current = reader
        if (current != null && current.width == width && current.height == height) return true
        val next = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        next.setOnImageAvailableListener({ source ->
            val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                val now = SystemClock.uptimeMillis()
                if (now - lastFrame >= FRAME_MS) {
                    lastFrame = now
                    val plane = image.planes[0]
                    NativeHost.nativeFrame(plane.buffer, image.width, image.height, plane.rowStride)
                }
            } finally {
                image.close()
            }
        }, captureHandler)
        val dpi = resources.displayMetrics.densityDpi
        val shown = display
        if (shown == null) {
            display = runCatching {
                projection?.createVirtualDisplay("HRemote", width, height, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, captureHandler)
            }.getOrNull() ?: return false
        } else {
            shown.resize(width, height, dpi)
            shown.surface = next.surface
        }
        reader = next
        current?.close()
        scaleX = size.x / width.toFloat()
        scaleY = size.y / height.toFloat()
        return true
    }

    // Rotating or folding the phone changes the screen's shape.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (alive) capture()
    }

    /** One input from the viewer, on the input thread. */
    private fun perform(line: String) {
        val control = ControlService.instance ?: return
        val part = line.split(SEP)
        when (part[0]) {
            "m" -> {
                if (part.size < 5) return
                when (part[1].toIntOrNull()) {
                    WM_MOUSEMOVE -> control.pointerMove((part[2].toFloatOrNull() ?: return) * scaleX,
                                                        (part[3].toFloatOrNull() ?: return) * scaleY)
                    WM_LBUTTONDOWN -> control.pointerDown()
                    WM_LBUTTONUP -> control.pointerUp()
                    // The wire double click stands for a whole second click.
                    WM_LBUTTONDBLCLK -> { control.pointerDown(); control.pointerUp() }
                    WM_RBUTTONDOWN -> control.back()
                    WM_MBUTTONDOWN -> control.home()
                    WM_MOUSEWHEEL -> control.scroll(up = (part[4].toIntOrNull() ?: 0) > 0)
                }
            }
            "k" -> {
                if (part.size < 4) return
                val kind = part[1].toIntOrNull()
                if (kind == KEY_DOWN || kind == SYS_KEY_DOWN) control.key(part[2].toIntOrNull() ?: 0, part[3].toIntOrNull() ?: 0)
            }
            "r" -> control.releaseAll()
        }
    }

    private fun pollEvents() {
        var changed = false
        while (true) {
            val event = NativeHost.nativePoll() ?: break
            val body = event.substring(1)
            changed = true
            when (event[0]) {
                'I' -> body.split(SEP).let { state = state.copy(id = it[0], password = it.getOrElse(1) { "" }) }
                'S' -> state = state.copy(status = body)
                'R' -> body.split(SEP).let {
                    state = state.copy(request = it[0] to it.getOrElse(1) { "" })
                    notifications().notify(NOTE_REQUEST, requestNotification(it[0], it.getOrElse(1) { "" }))
                }
                'C' -> {
                    state = state.copy(request = null, viewer = body)
                    notifications().cancel(NOTE_REQUEST)
                }
                'E' -> {
                    state = state.copy(request = null, viewer = null, status = body)
                    notifications().cancel(NOTE_REQUEST)
                }
                'X' -> {
                    fail(body.ifEmpty { null })
                    return
                }
            }
        }
        if (changed) {
            notifications().notify(NOTE_SHARING, sharingNotification())
            listener?.invoke()
        }
    }

    private fun answer(answer: String) {
        if (answer.isEmpty() || state.request == null) return
        NativeHost.nativeCommand(answer)
        state = state.copy(request = null)
        notifications().cancel(NOTE_REQUEST)
        listener?.invoke()
    }

    /** Stops sharing; `reason` is shown when it was not the user's choice. */
    private fun fail(reason: String?) {
        alive = false
        main.removeCallbacks(poll)
        ControlService.instance?.releaseAll()
        display?.release(); display = null
        reader?.close(); reader = null
        runCatching { projection?.stop() }
        projection = null
        captureThread?.quitSafely(); captureThread = null; captureHandler = null
        if (NativeHost.nativeRunning()) NativeHost.nativeStop()
        notifications().cancel(NOTE_REQUEST)
        state = State(failure = reason)
        listener?.invoke()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        if (alive) fail(null)
        super.onDestroy()
    }

    private fun notifications() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun open(): PendingIntent = PendingIntent.getActivity(this, 0,
        Intent(this, HostActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun command(request: Int, action: String, answer: String? = null): PendingIntent = PendingIntent.getService(this, request,
        Intent(this, HostService::class.java).setAction(action).putExtra(EXTRA_ANSWER, answer),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun sharingNotification(): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.ic_menu_share)
        .setContentTitle(getString(R.string.host_title))
        .setContentText(when {
            state.viewer != null -> getString(R.string.host_connected, state.viewer)
            state.id.isNotEmpty() -> getString(R.string.host_waiting, state.id)
            else -> getString(R.string.host_starting)
        })
        .setContentIntent(open())
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(Notification.Action.Builder(null, getString(R.string.host_stop), command(1, ACTION_STOP)).build())
        .build()

    private fun requestNotification(viewer: String, name: String): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.ic_menu_share)
        .setContentTitle(getString(R.string.host_request_title))
        .setContentText(getString(R.string.host_request, name, viewer))
        .setContentIntent(open())
        .setAutoCancel(true)
        .addAction(Notification.Action.Builder(null, getString(R.string.host_allow_control), command(2, ACTION_ANSWER, "y")).build())
        .addAction(Notification.Action.Builder(null, getString(R.string.host_allow_view), command(3, ACTION_ANSWER, "v")).build())
        .addAction(Notification.Action.Builder(null, getString(R.string.host_decline), command(4, ACTION_ANSWER, "n")).build())
        .build()

    companion object {
        const val ACTION_START = "io.github.hientrannt.hmacviewer.host.START"
        const val ACTION_STOP = "io.github.hientrannt.hmacviewer.host.STOP"
        const val ACTION_ANSWER = "io.github.hientrannt.hmacviewer.host.ANSWER"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_ANSWER = "answer"

        /** The current state, for [HostActivity]; read and written on the main thread. */
        var state = State()
            private set

        /** Called on the main thread whenever [state] changes. */
        var listener: (() -> Unit)? = null

        /** The failure has been shown; do not show it again. */
        fun acknowledgeFailure() {
            state = state.copy(failure = null)
        }

        private const val CHANNEL = "host"
        private const val NOTE_SHARING = 1
        private const val NOTE_REQUEST = 2
        private const val SEP = '\u001f'
        /** Longer side of the captured frames, in pixels. */
        private const val MAX_SIDE = 1280
        /** At most this often a frame is handed to the host. */
        private const val FRAME_MS = 60L
        private const val WM_MOUSEMOVE = 0x200
        private const val WM_LBUTTONDOWN = 0x201
        private const val WM_LBUTTONUP = 0x202
        private const val WM_LBUTTONDBLCLK = 0x203
        private const val WM_RBUTTONDOWN = 0x204
        private const val WM_MBUTTONDOWN = 0x207
        private const val WM_MOUSEWHEEL = 0x20a
        private const val KEY_DOWN = 1
        private const val SYS_KEY_DOWN = 3
    }
}

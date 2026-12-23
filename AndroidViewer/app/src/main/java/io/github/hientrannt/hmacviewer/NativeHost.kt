package io.github.hientrannt.hmacviewer

import java.nio.ByteBuffer

/**
 * Hosting in the Rust core (AndroidViewer/native/src/host.rs): another device
 * views and controls this phone. [HostService] feeds it the screen and
 * performs the input it hands back.
 */
object NativeHost {
    init {
        System.loadLibrary("hmacviewer")
    }

    /** Starts hosting in the background; follow it with [nativePoll]. */
    @JvmStatic external fun nativeStart(): Boolean
    @JvmStatic external fun nativeRunning(): Boolean

    /**
     * The next event, or null: `I`id␟password, `S`status, `R`viewer id␟name (a
     * request to answer), `C`viewer id (connected), `E`reason (the viewer's
     * session ended), `X`reason (hosting stopped; empty after [nativeStop]).
     */
    @JvmStatic external fun nativePoll(): String?

    /** `y` / `v` / `n` answer a request (control, view only, refuse); `x` ends the viewer's session. */
    @JvmStatic external fun nativeCommand(line: String)
    @JvmStatic external fun nativeStop()

    /** One captured frame: a direct buffer of RGBA_8888 rows, [stride] bytes apart. */
    @JvmStatic external fun nativeFrame(buffer: ByteBuffer, width: Int, height: Int, stride: Int)

    /**
     * The viewer's next input, waiting up to [timeoutMs]: `m`␟message␟x␟y␟wheel
     * (a Windows mouse message; x and y are pixels of the captured frame and
     * only meaningful for moves), `k`␟kind␟vk␟char, or `r` to release everything.
     */
    @JvmStatic external fun nativeNextInput(timeoutMs: Int): String?
}

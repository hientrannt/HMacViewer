package io.github.hientrannt.hmacviewer

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONTokener

/**
 * UltraViewer's security check (its command 60): the page of [url] in a web
 * view, where the user types the code it shows. Once the code is accepted the
 * page tells its host through `window.external.FromJS_CaptchaCorrect(a, b)` or
 * by writing `//captcha_correct::a::b||` into itself; [onDone] gets true once
 * that answer is kept for the next registration, false if the user cancels.
 */
class SecurityCheckDialog(private val activity: Activity, private val url: String,
                          private val onDone: (Boolean) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var finished = false
    private var dialog: AlertDialog? = null
    private lateinit var web: WebView
    private lateinit var note: TextView

    private val poll = object : Runnable {
        override fun run() {
            if (finished) return
            readPage()
            handler.postDelayed(this, 1500)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun show() {
        val dp = activity.resources.displayMetrics.density
        note = TextView(activity).apply {
            setText(R.string.security_check_message)
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), (8 * dp).toInt())
        }
        web = WebView(activity).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            isFocusable = true
            isFocusableInTouchMode = true
            // The page reports to its host as the Windows client's browser
            // exposes it: window.external.FromJS_CaptchaCorrect(a, b).
            addJavascriptInterface(External(), "external")
            webViewClient = Client()
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(note)
            // The page must fit between the title, the note and the buttons, or
            // its lower part (the "try another way" link) ends up under the
            // buttons where it cannot be reached; inside its own height it scrolls.
            val screen = activity.resources.displayMetrics.heightPixels / dp
            val height = (screen - 270).coerceIn(140f, 420f)
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (height * dp).toInt()))
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.security_check)
            .setView(content)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> finish(false) }
            .setNeutralButton(R.string.reload, null)
            .show()
        // A dialog decides at creation whether it takes text input, and a web
        // view does not count: without this the keyboard never opens for the
        // page's code field.
        dialog?.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        // Reload must not close the dialog, so it is wired after show().
        dialog?.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            note.setText(R.string.security_check_message)
            web.loadUrl(url)
        }
        web.loadUrl(url)
        handler.postDelayed(poll, 1500)
    }

    private fun finish(passed: Boolean) {
        if (finished) return
        finished = true
        handler.removeCallbacks(poll)
        dialog?.dismiss()
        web.stopLoading()
        web.destroy()
        onDone(passed)
    }

    /** The Windows client also polls the page for its answer marker, in case the callback is missed. */
    private fun readPage() {
        if (finished) return
        web.evaluateJavascript("(function(){return document.documentElement?document.documentElement.outerHTML:'';})()") { json ->
            val html = runCatching { JSONTokener(json).nextValue() as? String }.getOrNull()
            if (!finished && !html.isNullOrEmpty() && NativeSession.nativeSecurityCheckAnswer(html, true)) finish(true)
        }
    }

    /** `window.external` for the page; its methods run on a WebView thread. */
    private inner class External {
        @JavascriptInterface
        @Suppress("FunctionName", "unused")
        fun FromJS_CaptchaCorrect(first: String?, answer: String?) {
            val text = answer?.trim().orEmpty()
            handler.post {
                if (!finished && NativeSession.nativeSecurityCheckAnswer(text, false)) finish(true)
            }
        }
    }

    private inner class Client : WebViewClient() {
        override fun onPageFinished(view: WebView, url: String?) = readPage()

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame && !finished) note.setText(R.string.security_check_failed)
        }
    }
}

package io.github.hientrannt.hmacviewer

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * UltraViewer's security check (its command 60), shown the way the Windows
 * client shows it: the page of [url] in a web view. The page answers through
 * `window.external.FromJS_CaptchaCorrect(a, b)` or by writing
 * `//captcha_correct::a::b||` into itself; [onDone] gets true once the answer
 * is kept for the next registration, false if the user cancels.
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
            addJavascriptInterface(Callback(), BRIDGE_NAME)
            webViewClient = Client()
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(note)
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (360 * dp).toInt()))
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.security_check)
            .setView(content)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> finish(false) }
            .setNeutralButton(R.string.reload, null)
            .show()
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

    /** The Windows client also polls the page, in case the callback is missed. */
    private fun readPage() {
        if (finished) return
        web.evaluateJavascript("(function(){return document.documentElement?document.documentElement.outerHTML:'';})()") { json ->
            val html = runCatching { JSONTokener(json).nextValue() as? String }.getOrNull()
            if (!finished && !html.isNullOrEmpty() && NativeSession.nativeSecurityCheckAnswer(html, true)) finish(true)
        }
    }

    private inner class Callback {
        /** Called by the page on a WebView thread: `name` is the `window.external` method. */
        @JavascriptInterface
        fun post(name: String, args: String) {
            if (!name.equals("FromJS_CaptchaCorrect", ignoreCase = true)) return
            val values = runCatching { JSONArray(args) }.getOrNull() ?: return
            if (values.length() < 2) return
            val answer = values.optString(1).trim()
            handler.post {
                if (!finished && NativeSession.nativeSecurityCheckAnswer(answer, false)) finish(true)
            }
        }
    }

    private inner class Client : WebViewClient() {
        // The bridge has to run before the page's own script. A WebView has no
        // "at document start" hook without extra libraries, so the page itself
        // is fetched here and handed over with the bridge as its first script.
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (!request.isForMainFrame || request.method != "GET") return null
            return runCatching { fetchWithBridge(request) }.getOrNull()
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            // For a page that did not come through fetchWithBridge.
            view.evaluateJavascript(BRIDGE, null)
        }

        override fun onPageFinished(view: WebView, url: String?) = readPage()

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame && !finished) note.setText(R.string.security_check_failed)
        }
    }

    private fun fetchWithBridge(request: WebResourceRequest): WebResourceResponse? {
        var target = URL(request.url.toString())
        val cookies = CookieManager.getInstance()
        repeat(5) {
            val connection = target.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            // HttpURLConnection undoes gzip only when it asked for it itself.
            for ((key, value) in request.requestHeaders) {
                if (!key.equals("Accept-Encoding", ignoreCase = true)) connection.setRequestProperty(key, value)
            }
            cookies.getCookie(target.toString())?.let { connection.setRequestProperty("Cookie", it) }
            val status = connection.responseCode
            for ((key, values) in connection.headerFields) {
                if (key.equals("Set-Cookie", ignoreCase = true)) values.forEach { cookies.setCookie(target.toString(), it) }
            }
            if (status in 300..399) {
                val location = connection.getHeaderField("Location") ?: return null
                connection.disconnect()
                target = URL(target, location)
                return@repeat
            }
            val type = connection.contentType.orEmpty()
            if (status != 200 || !type.contains("html", ignoreCase = true)) {
                connection.disconnect()
                return null
            }
            val charset = Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE).find(type)?.groupValues?.get(1) ?: "utf-8"
            val html = connection.inputStream.use { it.readBytes() }.toString(charset(charset))
            connection.disconnect()
            val script = "<script>$BRIDGE</script>"
            val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)
            val patched = if (head != null) html.replaceRange(head.range.last + 1, head.range.last + 1, script) else script + html
            return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(patched.toByteArray(Charsets.UTF_8)))
        }
        return null
    }

    private companion object {
        const val BRIDGE_NAME = "hviewerSecurityCheck"

        /**
         * UltraViewer's page branches on the embedded browser. The Windows
         * client hosts it in an Internet Explorer control, where
         * `String.prototype.includes` does not exist; there the page takes its
         * automatic branch and calls `FromJS_CaptchaCorrect` at once. Chrome
         * has `includes`, which sends the page down a manual branch that then
         * rejects every code. Presenting the official client's profile lets
         * the check complete on its own.
         */
        const val BRIDGE = """
(function () {
  if (window.__hviewerBridge) { return; }
  window.__hviewerBridge = true;
  try { delete String.prototype.includes; } catch (e) {}
  var post = function (name, args) {
    try { $BRIDGE_NAME.post(String(name), JSON.stringify(Array.prototype.map.call(args, String))); } catch (e) {}
  };
  var external = new Proxy({}, { get: function (target, name) {
    if (typeof name !== 'string' || name === 'then') { return undefined; }
    return function () { post(name, arguments); };
  } });
  try { Object.defineProperty(window, 'external', { value: external, configurable: true }); }
  catch (e) { try { window.external = external; } catch (e2) {} }
})();
"""
    }
}

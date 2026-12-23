package io.github.hientrannt.hmacviewer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * "Let another device control this phone": starts and stops [HostService],
 * shows this phone's ID and password, and asks about incoming connections.
 */
@android.annotation.TargetApi(Build.VERSION_CODES.O)
class HostActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var idView: TextView
    private lateinit var controlNote: TextView
    private lateinit var controlButton: Button
    private lateinit var shareButton: Button
    private var requestDialog: AlertDialog? = null
    private var askedFor: Pair<String, String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val pad = (20 * dp).toInt()
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        column.addView(TextView(this).apply {
            text = getString(R.string.host_title); textSize = 24f; setTypeface(typeface, Typeface.BOLD)
        })
        column.addView(TextView(this).apply {
            text = getString(R.string.host_intro); setTextColor(Color.GRAY); setPadding(0, (8 * dp).toInt(), 0, (16 * dp).toInt())
        })
        idView = TextView(this).apply {
            textSize = 26f; gravity = Gravity.CENTER; setTextIsSelectable(true); setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(0, (12 * dp).toInt(), 0, (12 * dp).toInt())
        }
        column.addView(idView)
        statusView = TextView(this).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, (16 * dp).toInt()) }
        column.addView(statusView)
        shareButton = Button(this).apply { textSize = 18f; setOnClickListener { toggle() } }
        column.addView(shareButton)
        controlNote = TextView(this).apply { setPadding(0, (24 * dp).toInt(), 0, (8 * dp).toInt()) }
        column.addView(controlNote)
        controlButton = Button(this).apply {
            text = getString(R.string.host_open_accessibility)
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        column.addView(controlButton)
        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onResume() {
        super.onResume()
        HostService.listener = ::render
        render()
    }

    override fun onPause() {
        HostService.listener = null
        super.onPause()
    }

    private fun render() {
        val state = HostService.state
        idView.visibility = if (state.id.isEmpty()) View.GONE else View.VISIBLE
        idView.text = getString(R.string.host_id_password, state.id.chunked(3).joinToString(" "), state.password)
        statusView.text = when {
            state.viewer != null -> getString(R.string.host_connected, state.viewer)
            state.running && state.id.isNotEmpty() -> getString(R.string.host_enter_on_other)
            state.running -> getString(R.string.host_starting)
            else -> ""
        }
        shareButton.text = getString(if (state.running) R.string.host_stop else R.string.host_start)
        val control = ControlService.instance != null
        controlNote.text = getString(if (control) R.string.host_control_on else R.string.host_control_off)
        controlButton.visibility = if (control) View.GONE else View.VISIBLE

        val request = state.request
        if (request == null) {
            requestDialog?.dismiss(); requestDialog = null; askedFor = null
        } else if (askedFor != request) {
            askedFor = request
            requestDialog?.dismiss()
            requestDialog = AlertDialog.Builder(this)
                .setTitle(R.string.host_request_title)
                .setMessage(getString(R.string.host_request, request.second, request.first))
                .setCancelable(false)
                .setPositiveButton(R.string.host_allow_control) { _, _ -> answer("y") }
                .setNeutralButton(R.string.host_allow_view) { _, _ -> answer("v") }
                .setNegativeButton(R.string.host_decline) { _, _ -> answer("n") }
                .show()
        }

        val failure = state.failure
        if (failure != null) {
            HostService.acknowledgeFailure()
            // UltraViewer can answer the registration with a security check.
            val language = if (resources.configuration.locales[0].language == "vi") "vi" else "en"
            val check = NativeSession.nativeSecurityCheckUrl(language)
            if (check != null) {
                SecurityCheckDialog(this, check) { passed -> if (passed) share() }.show()
            } else {
                AlertDialog.Builder(this).setTitle(R.string.host_stopped).setMessage(failure)
                    .setPositiveButton(R.string.ok, null).show()
            }
        }
    }

    private fun answer(answer: String) {
        startService(Intent(this, HostService::class.java).setAction(HostService.ACTION_ANSWER)
            .putExtra(HostService.EXTRA_ANSWER, answer))
    }

    private fun toggle() {
        if (HostService.state.running) {
            startService(Intent(this, HostService::class.java).setAction(HostService.ACTION_STOP))
        } else {
            share()
        }
    }

    /** Asks for what sharing needs, in order: notifications, then the screen. */
    private fun share() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            return
        }
        captureScreen()
    }

    // Sharing works without notifications too; the request then shows only on this screen.
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) captureScreen()
    }

    private fun captureScreen() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    @Deprecated("The platform's result API; this app has no AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE || resultCode != RESULT_OK || data == null) return
        startForegroundService(Intent(this, HostService::class.java).setAction(HostService.ACTION_START)
            .putExtra(HostService.EXTRA_CODE, resultCode).putExtra(HostService.EXTRA_DATA, data))
    }

    private companion object {
        const val REQUEST_CAPTURE = 1
        const val REQUEST_NOTIFICATIONS = 2
    }
}

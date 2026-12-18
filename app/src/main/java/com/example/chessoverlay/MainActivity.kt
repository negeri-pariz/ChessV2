package com.example.chessoverlay

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.doAfterTextChanged

class MainActivity : ComponentActivity() {

    private lateinit var prefs: Prefs
    private lateinit var permStatus: TextView

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                launchService(result.resultCode, data)
            } else {
                toast("Screen capture permission was denied")
            }
        }

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            requestProjection() // continue regardless of the answer
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(32))
        }
        col.addView(title("Chess Overlay (offline)"))
        col.addView(note("Local Stockfish only. No internet permission, no API keys."))

        // ---- Elo ----
        col.addView(header("Engine strength"))
        val full = Switch(this).apply {
            text = "Full Strength Arrows"
            isChecked = prefs.fullStrength
        }
        val eloEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(prefs.elo.toString())
            minEms = 4
        }
        val seek = SeekBar(this).apply {
            max = 3500 // 100..3600
            progress = prefs.elo - 100
        }
        fun applyFull(on: Boolean) {
            seek.isEnabled = !on
            eloEdit.isEnabled = !on
        }
        full.setOnCheckedChangeListener { _, c ->
            prefs.fullStrength = c
            applyFull(c)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    prefs.elo = p + 100
                    eloEdit.setText((p + 100).toString())
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        eloEdit.doAfterTextChanged {
            val v = it.toString().toIntOrNull()
            if (v != null && v in 100..3600) {
                prefs.elo = v
                if (seek.progress != v - 100) seek.progress = v - 100
            }
        }
        applyFull(prefs.fullStrength)
        col.addView(full)
        val eloRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(TextView(context).apply { text = "Elo (100\u20133600): " })
            addView(eloEdit)
        }
        col.addView(eloRow)
        col.addView(seek)
        col.addView(note("Limited mode uses UCI_LimitStrength/UCI_Elo (Stockfish floor 1320, cap 3190). Below 1320 maps to Skill Level 0\u20135; above 3190 = full strength."))

        // ---- Side ----
        col.addView(header("I am playing"))
        col.addView(radios(listOf("White", "Black"), if (prefs.playingWhite) 0 else 1) {
            prefs.playingWhite = it == 0
        })

        // ---- Capture mode ----
        col.addView(header("Capture mode"))
        val modes = listOf(0, 1, 2, 3)
        col.addView(radios(listOf("Manual", "1s", "2s", "3s"), modes.indexOf(prefs.autoSeconds).coerceAtLeast(0)) {
            prefs.autoSeconds = modes[it]
        })
        col.addView(note("Manual = tap \"Scan\" on the floating card."))

        // ---- Display ----
        col.addView(header("Display"))
        col.addView(Switch(this).apply {
            text = "Show Arrows"
            isChecked = prefs.showArrows
            setOnCheckedChangeListener { _, c -> prefs.showArrows = c }
        })
        col.addView(Switch(this).apply {
            text = "Preview Opponent Reply"
            isChecked = prefs.showReply
            setOnCheckedChangeListener { _, c -> prefs.showReply = c }
        })
        col.addView(button("Calibrate Board") { calibrate() })
        col.addView(note("Open your chess app first, tap this, drag the corners until the grid sits exactly on the 64 squares, then Save."))

        // ---- Permissions ----
        col.addView(header("Permissions"))
        permStatus = TextView(this)
        col.addView(permStatus)
        col.addView(button("Grant \"Display over other apps\"") { requestOverlayPermission() })

        // ---- Start ----
        col.addView(button("Start Overlay") { onStartClicked() })
        col.addView(button("Stop Overlay") {
            stopService(Intent(this, OverlayService::class.java))
            toast("Overlay stopped")
        })
        col.addView(note("First use: with the starting position on screen and your colour at the bottom, tap \"Learn\" on the floating card once so the app can learn your piece set."))

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        val overlay = Settings.canDrawOverlays(this)
        val notif = Build.VERSION.SDK_INT < 33 ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val cal = prefs.board != null
        permStatus.text = "Display over other apps: ${if (overlay) "granted" else "NOT granted"}\n" +
                "Notifications: ${if (notif) "granted" else "not granted"}\n" +
                "Screen capture: asked when you tap Start Overlay\n" +
                "Board calibrated: ${if (cal) "yes" else "no"}"
    }

    /* ------------------------------ actions ------------------------------ */

    private fun requestOverlayPermission() {
        startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        )
    }

    private fun calibrate() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Grant \"Display over other apps\" first")
            requestOverlayPermission()
            return
        }
        CalibrationOverlay(applicationContext, prefs).show()
        toast("Switch to your chess app and fit the grid")
        moveTaskToBack(true)
    }

    private fun onStartClicked() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Grant \"Display over other apps\" first")
            requestOverlayPermission()
            return
        }
        if (prefs.board == null) {
            toast("Calibrate the board first")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestProjection()
        }
    }

    private fun requestProjection() {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun launchService(resultCode: Int, data: Intent) {
        val i = Intent(this, OverlayService::class.java)
            .putExtra(OverlayService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(OverlayService.EXTRA_DATA, data)
        startForegroundService(i)
        moveTaskToBack(true)
    }

    /* ------------------------------ UI helpers ------------------------------ */

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun title(t: String) = TextView(this).apply {
        text = t
        textSize = 22f
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun header(t: String) = TextView(this).apply {
        text = t
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(18), 0, dp(6))
    }

    private fun note(t: String) = TextView(this).apply {
        text = t
        textSize = 12f
        setTextColor(0xFF6B7280.toInt())
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun radios(options: List<String>, selected: Int, onSelect: (Int) -> Unit): RadioGroup {
        val g = RadioGroup(this)
        g.orientation = RadioGroup.HORIZONTAL
        options.forEachIndexed { i, s ->
            g.addView(RadioButton(this).apply {
                text = s
                id = 1000 + i
            })
        }
        g.check(1000 + selected)
        g.setOnCheckedChangeListener { _, id -> onSelect(id - 1000) }
        return g
    }
}

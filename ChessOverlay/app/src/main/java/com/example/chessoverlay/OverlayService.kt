package com.example.chessoverlay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Foreground service that owns:
 *  - MediaProjection screen capture
 *  - Layer 1: click-through ArrowOverlayView
 *  - Layer 2: draggable mini-card (bubble <-> expanded bar)
 *  - Stockfish engine + board recognizer
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.example.chessoverlay.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "projection_data"
        private const val CHANNEL_ID = "overlay"
        private const val NOTIF_ID = 1
        /** Both overlay layers are hidden this long before each screenshot. */
        private const val HIDE_DELAY_MS = 120L
        /** Eval drop (centipawns) between scans that triggers a red arrow. */
        private const val BLUNDER_DROP_CP = 150
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var engine: StockfishEngine
    private lateinit var recognizer: BoardRecognizer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var screenW = 0
    private var screenH = 0
    private var density = 1f

    private lateinit var arrowView: ArrowOverlayView
    private lateinit var cardRoot: FrameLayout
    private lateinit var cardParams: WindowManager.LayoutParams
    private lateinit var bubble: TextView
    private lateinit var panel: LinearLayout
    private lateinit var bestText: TextView
    private lateinit var statusText: TextView
    private lateinit var debugText: TextView
    private lateinit var autoChip: TextView
    private lateinit var arrowsChip: TextView
    private lateinit var replyChip: TextView

    private var initialized = false
    private var destroyed = false
    private var scanning = false
    private var calibrating = false
    private var autoJob: Job? = null

    // last analysis cache
    private var lastKey: String? = null
    private var lastFen: String? = null
    private var lastRes: StockfishEngine.Result? = null
    private var lastEval: Int? = null
    private var lastRed: ArrowOverlayView.Arrow? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)
        density = resources.displayMetrics.density
        engine = StockfishEngine(this)
        recognizer = BoardRecognizer(TemplateSquareClassifier(prefs))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (initialized) return START_NOT_STICKY
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.let { readProjectionData(it) }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        startAsForeground()
        initialized = true
        try {
            setupCapture(code, data)
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        buildArrowLayer()
        buildCard()
        scope.launch {
            try {
                engine.start()
                setStatus("Ready. Tap Learn (start position), then Scan")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Engine: ${e.message}")
            }
        }
        refreshChips()
        startAuto()
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun readProjectionData(i: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else i.getParcelableExtra(EXTRA_DATA)

    /* ---------------------------------------------------------------- */
    /* Foreground + capture                                              */
    /* ---------------------------------------------------------------- */

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Chess overlay", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Chess overlay running")
            .setContentText("Offline Stockfish arrows. Tap to open settings.")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_delete), "Stop", stop
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun setupCapture(resultCode: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, data)
        projection = mp
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                if (!destroyed) stopSelf()
            }
        }
        projectionCallback = cb
        mp.registerCallback(cb, Handler(Looper.getMainLooper()))
        val (w, h) = OverlayUtil.screenSize(this)
        screenW = w
        screenH = h
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = mp.createVirtualDisplay(
            "chess-capture", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null
        )
    }

    private fun grabFrame(): Bitmap? {
        val img = imageReader?.acquireLatestImage() ?: return null
        try {
            val plane = img.planes[0]
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * screenW
            val full = Bitmap.createBitmap(screenW + rowPadding / pixelStride, screenH, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(plane.buffer)
            if (rowPadding == 0) return full
            val cropped = Bitmap.createBitmap(full, 0, 0, screenW, screenH)
            full.recycle()
            return cropped
        } finally {
            img.close()
        }
    }

    private suspend fun captureFrame(): Bitmap? {
        repeat(20) {
            val b = withContext(Dispatchers.Default) { grabFrame() }
            if (b != null) return b
            delay(50)
        }
        return null
    }

    /* ---------------------------------------------------------------- */
    /* Layer 1: arrows                                                   */
    /* ---------------------------------------------------------------- */

    private fun buildArrowLayer() {
        arrowView = ArrowOverlayView(this).apply {
            board = prefs.board
            whiteAtBottom = prefs.playingWhite
            showArrows = prefs.showArrows
            showReply = prefs.showReply
        }
        wm.addView(arrowView, OverlayUtil.fullScreenParams(this, touchable = false))
    }

    private fun hideLayers() {
        arrowView.visibility = View.INVISIBLE
        cardRoot.visibility = View.INVISIBLE
    }

    private fun showLayers() {
        arrowView.visibility = View.VISIBLE
        cardRoot.visibility = View.VISIBLE
    }

    /* ---------------------------------------------------------------- */
    /* Layer 2: mini-card                                                */
    /* ---------------------------------------------------------------- */

    private fun dp(v: Int) = (v * density).toInt()

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun chip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 11f
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(5), dp(8), dp(5))
        background = rounded(0xFF374151.toInt(), 8)
        setOnClickListener { onClick() }
    }

    private fun setChipOn(c: TextView, on: Boolean) {
        c.background = rounded(if (on) 0xFF15803D.toInt() else 0xFF374151.toInt(), 8)
    }

    private fun row(vararg chips: TextView): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(5), 0, 0)
        for (c in chips) {
            addView(c, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(4) })
        }
    }

    private fun buildCard() {
        bubble = TextView(this).apply {
            text = "\u265E"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC16A34A.toInt())
            }
            layoutParams = FrameLayout.LayoutParams(dp(48), dp(48))
        }

        bestText = TextView(this).apply {
            text = "BEST: \u2014"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        statusText = TextView(this).apply {
            text = "Starting engine\u2026"
            setTextColor(0xFF9CA3AF.toInt())
            textSize = 10f
            maxWidth = dp(230)
        }
        debugText = TextView(this).apply {
            setTextColor(0xFFFCD34D.toInt())
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            maxWidth = dp(230)
            visibility = View.GONE
        }
        autoChip = chip("Auto: off") { cycleAuto() }
        arrowsChip = chip("Arrows") {
            prefs.showArrows = !prefs.showArrows
            arrowView.showArrows = prefs.showArrows
            arrowView.invalidate()
            refreshChips()
        }
        replyChip = chip("Reply") {
            prefs.showReply = !prefs.showReply
            arrowView.showReply = prefs.showReply
            arrowView.invalidate()
            refreshChips()
        }
        val scanChip = chip("Scan") { scanOnce() }
        val calChip = chip("Calibrate") { startCalibration() }
        val learnChip = chip("Learn") { learnPieces() }
        val collapseChip = chip("\u2013") { collapse(true) }
        val closeChip = chip("\u00D7") { stopSelf() }

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(8), dp(8))
            background = rounded(0xCC0B1220.toInt(), 12)
            addView(bestText)
            addView(statusText)
            addView(debugText)
            addView(row(scanChip, autoChip, arrowsChip, replyChip))
            addView(row(calChip, learnChip, collapseChip, closeChip))
            visibility = View.GONE
        }

        cardRoot = FrameLayout(this).apply {
            addView(bubble)
            addView(panel)
        }

        cardParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(140)
        }

        attachDrag(bubble) { collapse(false) }
        attachDrag(panel, null)
        attachDrag(bestText, null)
        attachDrag(statusText, null)
        wm.addView(cardRoot, cardParams)
    }

    private fun collapse(collapsed: Boolean) {
        bubble.visibility = if (collapsed) View.VISIBLE else View.GONE
        panel.visibility = if (collapsed) View.GONE else View.VISIBLE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(v: View, onTap: (() -> Unit)?) {
        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX
                    sy = e.rawY
                    ox = cardParams.x
                    oy = cardParams.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - sx).toInt()
                    val dy = (e.rawY - sy).toInt()
                    if (abs(dx) > dp(4) || abs(dy) > dp(4)) moved = true
                    if (moved) {
                        cardParams.x = ox + dx
                        cardParams.y = oy + dy
                        wm.updateViewLayout(cardRoot, cardParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onTap?.invoke()
                    true
                }
                else -> false
            }
        }
    }

    private fun refreshChips() {
        if (!::autoChip.isInitialized) return
        autoChip.text = if (prefs.autoSeconds == 0) "Auto: off" else "Auto: ${prefs.autoSeconds}s"
        setChipOn(autoChip, prefs.autoSeconds > 0)
        arrowsChip.text = "Arrows: " + if (prefs.showArrows) "ON" else "OFF"
        setChipOn(arrowsChip, prefs.showArrows)
        replyChip.text = "Reply: " + if (prefs.showReply) "ON" else "OFF"
        setChipOn(replyChip, prefs.showReply)
    }

    private fun setStatus(msg: String) {
        if (::statusText.isInitialized) statusText.text = msg
    }

    /** Shows (or hides, when null) what the board reader saw, for troubleshooting. */
    private fun showDebug(msg: String?) {
        if (!::debugText.isInitialized) return
        debugText.text = msg ?: ""
        debugText.visibility = if (msg == null) View.GONE else View.VISIBLE
    }

    /* ---------------------------------------------------------------- */
    /* Scanning                                                          */
    /* ---------------------------------------------------------------- */

    private fun cycleAuto() {
        prefs.autoSeconds = (prefs.autoSeconds + 1) % 4 // off -> 1s -> 2s -> 3s -> off
        refreshChips()
        startAuto()
    }

    private fun startAuto() {
        autoJob?.cancel()
        val s = prefs.autoSeconds
        if (s <= 0) return
        autoJob = scope.launch {
            while (isActive) {
                scanOnce()
                delay(s * 1000L)
            }
        }
    }

    private fun scanOnce() {
        if (scanning || calibrating || destroyed) return
        scanning = true
        scope.launch {
            try {
                doScan()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Error: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                scanning = false
                if (!calibrating) showLayers()
            }
        }
    }

    private suspend fun doScan() {
        val board = prefs.board ?: run {
            setStatus("Calibrate the board first")
            return
        }
        if (!recognizer.isReady) {
            setStatus("Show the start position, then tap Learn")
            return
        }
        setStatus("Scanning\u2026")
        hideLayers()
        delay(HIDE_DELAY_MS) // let the compositor drop our own arrows from the mirror
        val shot = captureFrame()
        showLayers()
        if (shot == null) {
            setStatus("Capture failed")
            return
        }
        val white = prefs.playingWhite
        val fen = withContext(Dispatchers.Default) {
            recognizer.recognize(shot, board, white, if (white) 'w' else 'b')
        }
        shot.recycle()
        if (fen == null) {
            setStatus("Couldn't read board. What I saw (. = empty):")
            showDebug(recognizer.lastDebug)
            clearArrows()
            return
        }
        val key = "$fen|${prefs.fullStrength}|${prefs.elo}"
        if (key != lastKey || lastRes == null) {
            setStatus("Thinking\u2026")
            val res = engine.analyze(fen, StockfishEngine.Strength(prefs.fullStrength, prefs.elo))
            if (res == null) {
                setStatus("No legal moves")
                clearArrows()
                lastKey = null
                return
            }
            val eval = res.bestLine?.score ?: 0
            val pf = lastFen
            val pe = lastEval
            lastRed = null
            if (pf != null && pe != null && fen != pf && eval <= pe - BLUNDER_DROP_CP) {
                FenUtil.inferOpponentMove(pf, fen, white)?.let {
                    lastRed = ArrowOverlayView.Arrow(it.first, it.second)
                }
            }
            lastKey = key
            lastFen = fen
            lastEval = eval
            lastRes = res
        }
        showDebug(null)
        render()
        setStatus("Updated")
    }

    private fun arrow(m: String) = ArrowOverlayView.Arrow(m.substring(0, 2), m.substring(2, 4))

    private fun clearArrows() {
        arrowView.update(null, emptyList(), null, null, null)
        bestText.text = "BEST: \u2014"
    }

    private fun render() {
        val res = lastRes ?: return
        val fen = lastFen ?: return
        val best = res.bestMove
        val san = FenUtil.san(fen, best)
        val bl = res.bestLine
        bestText.text = "BEST: $san  (${bl?.display() ?: "?"})"

        val top = res.lines.firstOrNull { it.multipv == 1 }?.score ?: (bl?.score ?: 0)
        val yellows = res.lines
            .filter { it.multipv in 2..3 }
            .mapNotNull { l ->
                val m = l.pv.firstOrNull()
                if (m != null && m != best && top - l.score <= 80) arrow(m) else null
            }
        val reply = bl?.takeIf { it.pv.firstOrNull() == best }?.pv?.getOrNull(1) ?: res.ponder

        arrowView.board = prefs.board
        arrowView.whiteAtBottom = prefs.playingWhite
        arrowView.showArrows = prefs.showArrows
        arrowView.showReply = prefs.showReply
        arrowView.update(lastRed, yellows, arrow(best), san, reply?.let { arrow(it) })
    }

    /* ---------------------------------------------------------------- */
    /* Learn + calibrate                                                 */
    /* ---------------------------------------------------------------- */

    private fun learnPieces() {
        if (scanning || calibrating) return
        scanning = true
        scope.launch {
            try {
                val board = prefs.board ?: run {
                    setStatus("Calibrate the board first")
                    return@launch
                }
                setStatus("Learning pieces\u2026")
                hideLayers()
                delay(HIDE_DELAY_MS)
                val shot = captureFrame()
                showLayers()
                if (shot == null) {
                    setStatus("Capture failed")
                    return@launch
                }
                val white = prefs.playingWhite
                val ok = withContext(Dispatchers.Default) { recognizer.learnFromStart(shot, board, white) }
                shot.recycle()
                lastKey = null
                setStatus(if (ok) "Pieces learned \u2713 (now Scan)" else "Learn failed: show the FULL start position, grid on the 64 squares")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Error: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                scanning = false
                if (!calibrating) showLayers()
            }
        }
    }

    private fun startCalibration() {
        if (calibrating) return
        calibrating = true
        hideLayers()
        CalibrationOverlay(this, prefs) { saved ->
            calibrating = false
            showLayers()
            arrowView.board = prefs.board
            if (saved) {
                lastKey = null
                arrowView.update(null, emptyList(), null, null, null)
                setStatus("Board saved. Tap Learn / Scan")
            }
        }.show()
    }

    /* ---------------------------------------------------------------- */

    override fun onDestroy() {
        destroyed = true
        autoJob?.cancel()
        scope.cancel()
        runCatching { if (::arrowView.isInitialized) wm.removeView(arrowView) }
        runCatching { if (::cardRoot.isInitialized) wm.removeView(cardRoot) }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        projectionCallback?.let { cb -> runCatching { projection?.unregisterCallback(cb) } }
        runCatching { projection?.stop() }
        if (::engine.isInitialized) engine.close()
        super.onDestroy()
    }
}

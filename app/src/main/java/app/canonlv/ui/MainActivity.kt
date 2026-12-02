package app.canonlv.ui

import android.app.Activity
import android.app.PendingIntent
import android.content.*
import android.provider.MediaStore
import android.view.ViewGroup
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.canonlv.ptp.PtpFiles
import app.canonlv.ptp.PtpObject
import kotlinx.coroutines.channels.Channel
import android.content.res.Configuration
import android.view.GestureDetector
import android.view.MotionEvent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import app.canonlv.R
import app.canonlv.canon.EosCamera
import app.canonlv.canon.EosValues
import app.canonlv.ptp.PtpException
import app.canonlv.pipeline.LiveViewPipeline
import app.canonlv.ptp.PtpSession
import app.canonlv.ptp.PtpTransport
import app.canonlv.render.FrameStore
import app.canonlv.render.LiveViewRenderer
import app.canonlv.transport.PtpIpDiscovery
import app.canonlv.transport.PtpIpTransport
import app.canonlv.transport.UsbTransport
import kotlinx.coroutines.*
import java.io.File
import java.net.Inet4Address
import java.util.UUID
import javax.net.SocketFactory

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var landing: View
    private lateinit var live: View
    private lateinit var landingStatus: TextView
    private lateinit var liveStatus: TextView
    private lateinit var ipField: EditText
    private lateinit var gl: GLSurfaceView
    private lateinit var usb: UsbManager
    private val store = FrameStore()
    private lateinit var renderer: LiveViewRenderer
    private lateinit var root: FrameLayout
    private lateinit var settingsPanel: View
    private lateinit var overlayGroup: View
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private var overlaysShown = true
    private val hideOverlays = Runnable {
        overlaysShown = false
        overlayGroup.animate().alpha(0f).setDuration(250).withEndAction { if (!overlaysShown) overlayGroup.visibility = View.INVISIBLE }
    }

    /** Shows the controls and (re)starts the idle timer. */
    private fun kickOverlays() {
        overlaysShown = true
        overlayGroup.animate().cancel(); overlayGroup.visibility = View.VISIBLE; overlayGroup.alpha = 1f
        ui.removeCallbacks(hideOverlays); ui.postDelayed(hideOverlays, 5000)
    }
    private lateinit var gridOverlay: GridOverlay
    private lateinit var infoText: TextView
    private lateinit var peakButton: Button
    private var stats = ""
    private var lastLine = "Bereit"
    private var screen = LANDING
    private lateinit var transfer: View
    private lateinit var transferStatus: TextView
    private lateinit var grid: GridView
    private lateinit var sendButton: Button
    private val thumbs = HashMap<Int, Bitmap>()
    private val picked = LinkedHashSet<Int>()
    private val saved = HashSet<Int>()
    private lateinit var camName: TextView
    private lateinit var camImage: ImageView
    private lateinit var connBadge: TextView
    private lateinit var connectRow: View
    private lateinit var disconnectPill: View
    private lateinit var tileLive: View
    private lateinit var tileRaw: View
    private var connected = false; private var camLabel = ""; private var connKind = ""
    private var cmds: Channel<Int>? = null // screen requests for the running session
    private var screenJob: Job? = null
    private var files: List<PtpObject> = emptyList()
    private var progress: String? = null
    private var downloads: Channel<List<PtpObject>>? = null
    private var activeCam: EosCamera? = null // non-null only while a session is running
    private var cx = -1; private var cy = -1 // zoom window centre in live-view image pixels
    private val zoomLock = Mutex()
    private val prefs by lazy { getPreferences(MODE_PRIVATE) }
    private val log = DebugLog { line -> lastLine = line.substringAfter("  ").trim(); runOnUiThread { refresh() } }

    private fun exposureText(): String {
        val c = activeCam ?: return ""
        val tv = EosValues.shutter(c.prop(EosValues.PROP_SHUTTER))?.let { if ('/' in it) "$it s" else "$it\" " }
        return listOfNotNull(EosValues.iso(c.prop(EosValues.PROP_ISO))?.let { "ISO $it" }, tv, EosValues.aperture(c.prop(EosValues.PROP_APERTURE)),
            EosValues.expComp(c.prop(EosValues.PROP_EXP_COMP)), EosValues.battery(c.prop(EosValues.PROP_BATTERY))).joinToString("   ")
    }

    private fun refresh() {
        landingStatus.text = lastLine
        transferStatus.text = progress ?: lastLine
        val z = activeCam?.zoom ?: 1
        infoText.text = exposureText(); infoText.visibility = if (prefs.getBoolean("info", true) && infoText.text.isNotEmpty()) View.VISIBLE else View.GONE
        gridOverlay.on = prefs.getBoolean("grid", false); gridOverlay.invalidate()
        liveStatus.text = lastLine + (if (stats.isEmpty()) "" else "\n$stats") + (if (z > 1) "  ${z}×" else "")
    }
    private var job: Job? = null

    private val permReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val d = i.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            if (d != null && i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect(d) else log.log("USB-Berechtigung abgelehnt")
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(color: Int, r: Int = 14) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    private fun overlayButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; setTextColor(Color.WHITE); isAllCaps = false; background = round(0x99000000.toInt(), 10)
        setPadding(dp(14), 0, dp(14), 0); minHeight = 0; minimumHeight = dp(40); setOnClickListener { onClick() }
    }

    private fun pill(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; setTextColor(0xFF2B2B2B.toInt()); textSize = 16f; gravity = Gravity.CENTER
        background = GradientDrawable().apply { setStroke(dp(1), 0xFF555555.toInt()); cornerRadius = dp(28).toFloat() }
        setPadding(dp(32), dp(12), dp(32), dp(12)); setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10); gravity = Gravity.CENTER_HORIZONTAL }
    }

    private fun tile(icon: Int, label: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = round(Color.WHITE, 6); setPadding(dp(8), dp(24), dp(8), dp(24))
        addView(ImageView(context).apply { setImageResource(icon) }, LinearLayout.LayoutParams(dp(64), dp(64)))
        addView(TextView(context).apply { text = label; gravity = Gravity.CENTER; textSize = 15f; setTextColor(0xFF444444.toInt()); setPadding(0, dp(12), 0, 0) })
        setOnClickListener { if (connected) onClick() }
        layoutParams = LinearLayout.LayoutParams(0, dp(170), 1f).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) }
    }

    /** Camera Connect style home: camera + name, connect / disconnect pill, tiles that unlock once connected. */
    private fun buildLanding(): View {
        landingStatus = TextView(this).apply { setTextColor(0xFF7A7F85.toInt()); textSize = 12f; text = lastLine; gravity = Gravity.CENTER; setPadding(0, dp(16), 0, 0) }
        camName = TextView(this).apply { textSize = 24f; typeface = Typeface.DEFAULT_BOLD; setTextColor(0xFF2B2B2B.toInt()) }
        connBadge = TextView(this).apply { textSize = 13f; setTextColor(0xFF2E9E5B.toInt()) }
        ipField = EditText(this).apply {
            hint = "Feste IP (optional, sonst automatische Suche)"; setHintTextColor(0xFF9AA0A6.toInt()); setTextColor(0xFF2B2B2B.toInt()); textSize = 13f
            setSingleLine(); inputType = InputType.TYPE_CLASS_PHONE; background = round(Color.WHITE, 8); setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14); setMargins(dp(8), dp(14), dp(8), 0) }
        }
        connectRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(pill("Per USB verbinden") { findAndConnect() }); addView(pill("Per WLAN verbinden") { connectWifi() })
        }
        disconnectPill = pill("Trennen") { job?.cancel() }
        tileLive = tile(R.drawable.ic_live, "Remote Live-View") { cmds?.trySend(LIVE) }
        tileRaw = tile(R.drawable.ic_images, "RAW-Bilder auf der Kamera") { cmds?.trySend(TRANSFER) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(32), dp(16), dp(24))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(8), dp(8))
                camImage = ImageView(context).apply {
                    adjustViewBounds = true; maxWidth = dp(150); maxHeight = dp(110)
                    val f = File(filesDir, "camera.png")
                    if (f.exists()) setImageBitmap(BitmapFactory.decodeFile(f.path)) else setImageResource(R.drawable.ic_camera)
                    // Own picture instead of a bundled one: Canon's product photos are not ours to ship.
                    setOnLongClickListener { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), PICK_IMAGE); true }
                }
                addView(camImage)
                addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, 0, 0); addView(camName); addView(connBadge) })
            })
            addView(connectRow); addView(disconnectPill); addView(ipField)
            addView(LinearLayout(context).apply { setPadding(0, dp(24), 0, 0); addView(tileLive); addView(tileRaw) })
            addView(landingStatus)
            addView(TextView(context).apply { text = "Log teilen"; setTextColor(0xFF2B6FD6.toInt()); textSize = 13f; gravity = Gravity.CENTER; setPadding(0, dp(12), 0, 0); setOnClickListener { share() } })
        }
        setConnected(connected, camLabel, connKind)
        return ScrollView(this).apply {
            setBackgroundColor(0xFFF1F3F5.toInt())
            addView(FrameLayout(context).apply { addView(column, FrameLayout.LayoutParams(minOf(resources.displayMetrics.widthPixels, dp(560)), -2, Gravity.CENTER_HORIZONTAL)) })
        }
    }

    private fun setConnected(c: Boolean, label: String = "", kind: String = "") = runOnUiThread {
        connected = c; camLabel = label; connKind = kind
        if (c) prefs.edit().putString("cam", label).apply()
        camName.text = (if (c) label else prefs.getString("cam", "")!!).removePrefix("Canon ").ifEmpty { "Keine Kamera" }
        connBadge.text = if (c) "● verbunden · $kind" else "nicht verbunden"
        connBadge.setTextColor(if (c) 0xFF2E9E5B.toInt() else 0xFF7A7F85.toInt())
        connectRow.visibility = if (c) View.GONE else View.VISIBLE; ipField.visibility = connectRow.visibility
        disconnectPill.visibility = if (c) View.VISIBLE else View.GONE
        tileLive.alpha = if (c) 1f else 0.4f; tileRaw.alpha = tileLive.alpha
    }

    private fun updatePicked() { sendButton.text = if (picked.isEmpty()) "Übertragen" else "Übertragen (${picked.size})" }

    private val gridAdapter = object : BaseAdapter() {
        override fun getCount() = files.size
        override fun getItem(p: Int) = files[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, v: View?, parent: ViewGroup): View {
            val o = files[p]
            val cell = (v as? Square) ?: Square(this@MainActivity).apply {
                addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF2A2A2E.toInt()) }, FrameLayout.LayoutParams(-1, -1))
                addView(TextView(context).apply { setTextColor(Color.WHITE); textSize = 10f; setBackgroundColor(0x99000000.toInt()); setPadding(dp(4), dp(2), dp(4), dp(2)); setSingleLine() },
                    FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
                addView(TextView(context).apply { setTextColor(Color.WHITE); textSize = 12f; gravity = Gravity.CENTER; setPadding(dp(6), dp(2), dp(6), dp(2)) },
                    FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(4), dp(4), 0) })
            }
            (cell.getChildAt(0) as ImageView).setImageBitmap(thumbs[o.handle])
            (cell.getChildAt(1) as TextView).text = "${o.name}  %.0f MB".format(o.size / 1e6)
            val badge = cell.getChildAt(2) as TextView
            val sel = o.handle in picked; val done = o.handle in saved
            badge.text = if (done) "✓ geladen" else if (sel) "✓" else ""
            badge.background = if (done) round(0xFF2E9E5B.toInt(), 10) else if (sel) round(0xFF2B6FD6.toInt(), 10) else null
            cell.foreground = if (sel) GradientDrawable().apply { setStroke(dp(3), 0xFF2B6FD6.toInt()); cornerRadius = 0f } else null
            return cell
        }
    }

    private fun buildTransfer(): View {
        transferStatus = TextView(this).apply { setTextColor(0xFF9A9AA2.toInt()); textSize = 12f; setPadding(dp(16), dp(4), dp(16), dp(8)) }
        grid = GridView(this).apply {
            adapter = gridAdapter; numColumns = GridView.AUTO_FIT; columnWidth = dp(110); stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(6); verticalSpacing = dp(6); setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnItemClickListener { _, _, pos, _ ->
                val h = files[pos].handle
                if (!picked.remove(h)) picked += h
                gridAdapter.notifyDataSetChanged(); updatePicked()
            }
        }
        sendButton = overlayButton("Übertragen") {
            val sel = files.filter { it.handle in picked }
            if (sel.isNotEmpty() && downloads?.trySend(sel)?.isSuccess == true) {
                picked.clear(); gridAdapter.notifyDataSetChanged(); updatePicked(); log.log("${sel.size} Datei(en) in der Warteschlange")
            }
        }
        val top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(12), dp(12), 0)
            addView(overlayButton("Zurück") { screenJob?.cancel() })
            addView(TextView(context).apply { text = "RAW-Bilder"; setTextColor(Color.WHITE); textSize = 18f; typeface = Typeface.DEFAULT_BOLD; setPadding(dp(16), 0, 0, 0) })
        }
        val bottom = LinearLayout(this).apply {
            setPadding(dp(12), dp(8), dp(12), dp(12))
            addView(overlayButton("Alle") { picked.addAll(files.map { it.handle }); gridAdapter.notifyDataSetChanged(); updatePicked() })
            addView(sendButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0E0E10.toInt())
            addView(top); addView(transferStatus); addView(grid, LinearLayout.LayoutParams(-1, 0, 1f)); addView(bottom)
        }
    }

    private fun fmtDate(d: String) = if (d.length >= 13) "${d.take(4)}-${d.substring(4, 6)}-${d.substring(6, 8)} ${d.substring(9, 11)}:${d.substring(11, 13)}" else d

    /**
     * Waits for the next item, polling camera events every 500 ms meanwhile. The official app keeps asking for events all the time; a host
     * that goes quiet makes the camera show "waiting to connect" and drop the Wi-Fi.
     */
    private suspend fun <T : Any> receiveKeepAlive(q: Channel<T>, cam: EosCamera): T {
        while (true) {
            withTimeoutOrNull(500) { q.receive() }?.let { return it }
            cam.pollEvents()
        }
    }

    private suspend fun runTransfer(s: PtpSession, cam: EosCamera) {
        val handles = PtpFiles.handles(s).takeLast(300) // newest 300 objects; scanning thousands would take minutes
        val raws = ArrayList<PtpObject>()
        for ((i, h) in handles.withIndex()) {
            currentCoroutineContext().ensureActive()
            PtpFiles.rawInfo(s, h)?.let { raws += it }
            if (i % 10 == 0) { progress = "Lese Dateiliste… $i/${handles.size}"; runOnUiThread { refresh() } }
        }
        raws.sortByDescending { it.date }
        files = raws; progress = null; thumbs.clear(); picked.clear(); saved.clear()
        runOnUiThread { gridAdapter.notifyDataSetChanged(); updatePicked(); refresh() }
        log.log(if (raws.isEmpty()) "Keine RAW-Dateien gefunden" else "${raws.size} RAW-Dateien – antippen zum Auswählen")
        val q = Channel<List<PtpObject>>(Channel.UNLIMITED); downloads = q
        coroutineScope {
            launch { // thumbnails trickle in while the user already selects
                for (o in raws) {
                    ensureActive()
                    val d = try { PtpFiles.thumb(s, o.handle) } catch (e: PtpException) { null } ?: continue
                    BitmapFactory.decodeByteArray(d, 0, d.size)?.let { thumbs[o.handle] = it; runOnUiThread { gridAdapter.notifyDataSetChanged() } }
                }
            }
            try { while (true) for (o in receiveKeepAlive(q, cam)) download(s, o) } finally { downloads = null }
        }
    }

    /** Pulls the file in 2 MB pieces: bounded memory, visible progress, cancellable between pieces. */
    private suspend fun download(s: PtpSession, o: PtpObject) = withContext(Dispatchers.IO) {
        val (out, done) = openOut(o.name)
        val t0 = System.nanoTime(); var off = 0L
        try {
            while (off < o.size) {
                ensureActive()
                val d = PtpFiles.read(s, o.handle, off, minOf(2 shl 20, o.size - off).toInt())
                if (d.isEmpty()) throw java.io.IOException("camera returned no data at $off")
                out.write(d); off += d.size
                progress = "${o.name}  %.1f / %.1f MB  %.1f MB/s".format(off / 1e6, o.size / 1e6, off / 1e6 / ((System.nanoTime() - t0) / 1e9))
                runOnUiThread { refresh() }
            }
            out.close(); done(true)
            progress = null; saved += o.handle; runOnUiThread { gridAdapter.notifyDataSetChanged() }; log.log("✓ ${o.name} gespeichert (Download/CanonRAW)")
        } catch (e: Throwable) { runCatching { out.close() }; done(false); progress = null; throw e }
    }

    /** Output stream plus a callback that finalises (true) or discards (false) the file. */
    private fun openOut(name: String): Pair<java.io.OutputStream, (Boolean) -> Unit> {
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/CanonRAW"); put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)!!
            return contentResolver.openOutputStream(uri)!! to { ok ->
                if (ok) contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) else contentResolver.delete(uri, null, null)
            }
        }
        // shortcut: API 26-28 save to the app's own folder to avoid the storage permission; use MediaStore + permission if that matters
        val f = File(getExternalFilesDir("RAW"), name)
        return java.io.FileOutputStream(f) to { ok -> if (!ok) f.delete() }
    }

    private fun applyPeaking() {
        renderer.peaking = prefs.getBoolean("peak", false)
        renderer.peakThreshold = 0.05f + prefs.getInt("thr", 30) / 100f
        val c = Color.HSVToColor(floatArrayOf(prefs.getInt("hue", 0).toFloat(), 1f, 1f))
        renderer.peakColor = floatArrayOf(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f)
        peakButton.background = round(if (renderer.peaking) 0xFFE5322D.toInt() else 0x99000000.toInt(), 10)
        gl.requestRender()
    }

    private fun slider(label: String, key: String, max: Int, def: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(context).apply { text = label; setTextColor(Color.WHITE); textSize = 12f })
        addView(SeekBar(context).apply {
            this.max = max; progress = prefs.getInt(key, def)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, user: Boolean) { prefs.edit().putInt(key, p).apply(); applyPeaking() }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        })
    }

    // Maps a touch to the drawn image (0..1, top-left origin), accounting for letterbox/crop.
    private fun imagePoint(x: Float, y: Float): Pair<Float, Float> {
        val nx = x / gl.width * 2 - 1; val ny = 1 - y / gl.height * 2
        return ((nx / renderer.dispSx + 1) / 2).coerceIn(0f, 1f) to ((1 - ny / renderer.dispSy) / 2).coerceIn(0f, 1f)
    }

    /** New zoom-window centre for a tap on the currently shown (possibly zoomed) image. */
    private fun windowCentre(u: Float, v: Float, zNow: Int, zClamp: Int): Pair<Int, Int> {
        val w = store.width; val h = store.height
        if (cx < 0) { cx = w / 2; cy = h / 2 }
        val nx = if (zNow == 1) u * w else cx - w / (2f * zNow) + u * w / zNow
        val ny = if (zNow == 1) v * h else cy - h / (2f * zNow) + v * h / zNow
        val hw = w / (2f * zClamp); val hh = h / (2f * zClamp)
        return nx.coerceIn(hw, w - hw).toInt() to ny.coerceIn(hh, h - hh).toInt()
    }

    private fun onTap(x: Float, y: Float) {
        if (!overlaysShown) { kickOverlays(); return } // first tap only brings the controls back
        kickOverlays()
        val c = activeCam ?: return
        if (store.width == 0) return
        val (u, v) = imagePoint(x, y)
        scope.launch { zoomLock.withLock {
            val z = c.zoom
            val (nx, ny) = windowCentre(u, v, z, if (z == 1) 5 else z); cx = nx; cy = ny
            if (z > 1) c.zoomPosition(cx, cy)
        } }
    }

    /** Double tap cycles 1× → 5× → 10× → 1× (camera-side zoom, not digital). */
    private fun onDoubleTap(x: Float, y: Float) {
        if (overlaysShown) kickOverlays()
        val c = activeCam ?: return
        if (store.width == 0) return
        val (u, v) = imagePoint(x, y)
        scope.launch { zoomLock.withLock {
            val next = when (c.zoom) { 1 -> 5; 5 -> 10; else -> 1 }
            if (c.zoom == 1) { val (nx, ny) = windowCentre(u, v, 1, next); cx = nx; cy = ny }
            if (c.setZoom(next)) { if (next > 1) c.zoomPosition(cx, cy) else cx = -1 }
            else if (next == 10) c.setZoom(1) // 10× not supported: fall back instead of getting stuck at 5×
            refresh()
        } }
    }

    private fun buildLive(): View {
        gl = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            renderer = LiveViewRenderer(store) { fps, ms -> stats = "%d fps  %.0f ms".format(fps, ms); runOnUiThread { refresh() } }
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean { onTap(e.x, e.y); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { this@MainActivity.onDoubleTap(e.x, e.y); return true }
        })
        gl.setOnTouchListener { _, ev -> gestures.onTouchEvent(ev) }
        liveStatus = TextView(this).apply { setTextColor(Color.WHITE); background = round(0x88000000.toInt(), 8); textSize = 12f; setPadding(dp(10), dp(6), dp(10), dp(6)) }
        val bar = LinearLayout(this).apply {
            addView(overlayButton("Log") { share() })
            addView(overlayButton("Zurück") { screenJob?.cancel() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        peakButton = overlayButton("Peaking") { prefs.edit().putBoolean("peak", !prefs.getBoolean("peak", false)).apply(); applyPeaking() }
        gridOverlay = GridOverlay(this, renderer) { (activeCam?.zoom ?: 1) > 1 }
        infoText = TextView(this).apply { setTextColor(Color.WHITE); background = round(0x88000000.toInt(), 8); textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setPadding(dp(10), dp(6), dp(10), dp(6)); visibility = View.GONE }
        fun toggle(label: String, key: String, def: Boolean) = Switch(this).apply {
            text = label; setTextColor(Color.WHITE); isChecked = prefs.getBoolean(key, def)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(key, on).apply(); refresh() }
        }
        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = round(0xCC000000.toInt(), 12); setPadding(dp(14), dp(10), dp(14), dp(10)); visibility = View.GONE
            addView(toggle("Raster 3×3", "grid", false)); addView(toggle("Belichtungsinfos", "info", true))
            addView(slider("Peaking-Schwelle", "thr", 100, 30)); addView(slider("Peaking-Farbe", "hue", 360, 0))
        }
        val bottom = LinearLayout(this).apply {
            addView(peakButton)
            addView(overlayButton("Einstellungen") { settingsPanel.visibility = if (settingsPanel.visibility == View.GONE) View.VISIBLE else View.GONE }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            addView(overlayButton("Vollbild") { renderer.fill = !renderer.fill; gl.requestRender() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        applyPeaking()
        return FrameLayout(this).apply {
            addView(gl); addView(gridOverlay)
            addView(infoText, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(8), 0, 0, dp(8)) })
            // Everything the user operates fades out after a few idle seconds; the group itself is not clickable, so touches reach the image.
            overlayGroup = FrameLayout(context).apply {
                addView(liveStatus, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(8), dp(8), 0, 0) })
                addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })
                addView(settingsPanel, FrameLayout.LayoutParams(dp(280), -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(60)) })
                addView(bottom, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(8)) })
            }
            addView(overlayGroup, FrameLayout.LayoutParams(-1, -1))
        }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars()); systemBarsBehavior = 2 // BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        usb = getSystemService(USB_SERVICE) as UsbManager
        live = buildLive(); transfer = buildTransfer(); landing = buildLanding()
        root = FrameLayout(this).apply { addView(live); addView(transfer); addView(landing) }
        setContentView(root)
        show(LANDING)
        ContextCompat.registerReceiver(this, permReceiver, IntentFilter(ACTION_PERM), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    // configChanges keeps the activity (and the camera session) alive on rotation; only the landing layout needs rebuilding.
    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        val ip = ipField.text.toString()
        root.removeView(landing); landing = buildLanding(); ipField.setText(ip); root.addView(landing)
        show(screen); refresh()
    }

    private fun show(sc: Int) = runOnUiThread {
        screen = sc
        landing.visibility = if (sc == LANDING) View.VISIBLE else View.GONE
        live.visibility = if (sc == LIVE) View.VISIBLE else View.INVISIBLE
        transfer.visibility = if (sc == TRANSFER) View.VISIBLE else View.GONE
        if (sc != LIVE) stats = ""
        if (sc == LIVE) kickOverlays() else ui.removeCallbacks(hideOverlays)
    }

    // Only the cable being plugged in starts a session by itself. Every stop tears the session down so the camera is never left locked.
    override fun onStart() {
        super.onStart()
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) { intent.action = null; findAndConnect() }
    }
    override fun onStop() { job?.cancel(); super.onStop() }
    override fun onResume() { super.onResume(); gl.onResume() }
    override fun onPause() { gl.onPause(); super.onPause() }
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (screen == LIVE && overlaysShown && ev.action == MotionEvent.ACTION_DOWN) kickOverlays() // any touch on a control keeps it visible
        return super.dispatchTouchEvent(ev)
    }

    override fun onBackPressed() { if (screen != LANDING) screenJob?.cancel() else super.onBackPressed() }

    private fun findAndConnect() {
        val d = usb.deviceList.values.firstOrNull { UsbTransport.isPtp(it) }
        if (d == null) { log.log("Keine Kamera per USB gefunden – Kabel prüfen"); return }
        if (usb.hasPermission(d)) connect(d) else {
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERM).setPackage(packageName), PendingIntent.FLAG_MUTABLE)
            usb.requestPermission(d, pi)
        }
    }

    private fun connect(d: UsbDevice) = run(false) {
        log.log("Verbinde per USB…")
        UsbTransport.open(usb, d).also { if (it == null) log.log("USB öffnen fehlgeschlagen") }
    }

    private fun connectWifi() {
        val typed = ipField.text.toString().trim()
        val cm = getSystemService(ConnectivityManager::class.java)
        // A Wi-Fi network is bound explicitly (it may have no internet). A host outside every Wi-Fi subnet (camera on the
        // phone's own hotspot) is reached via the default route.
        val nets = cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }.map { n ->
            n to cm.getLinkProperties(n)?.linkAddresses.orEmpty().mapNotNull { (it.address as? Inet4Address)?.address?.take(3) }
        }
        val factoryFor = { h: String ->
            val p = h.split('.').take(3).map { it.toInt().toByte() }
            nets.firstOrNull { (_, prefixes) -> p in prefixes }?.first?.socketFactory ?: SocketFactory.getDefault()
        }
        run(true) {
            val host = typed.ifEmpty {
                log.log("Suche Kamera im Netz…")
                PtpIpDiscovery.find(factoryFor)?.also { log.log("Kamera gefunden: $it") }
            }
            if (host == null) { log.log("Keine Kamera gefunden – WLAN-Modus „Fernaufnahme“ aktiv?"); return@run null }
            log.log("Verbinde… (Kennung %s…)".format(guid().take(4).joinToString("") { "%02x".format(it) }))
            val desc = PtpIpTransport.fetchDescription(host, factoryFor(host))
            log.log("UPnP-Beschreibung: " + (desc?.let { d -> Regex("<(?:\\w+:)?(friendlyName|X_onService|X_targetId)[^>]*>([^<]*)<").findAll(d).joinToString { it.groupValues[2] } } ?: "keine Antwort"))
            // The camera sometimes ignores the first attempt (stale previous session, pending on-screen confirmation): retry a few times.
            for (attempt in 1..3) {
                try { return@run PtpIpTransport.connect(host, factoryFor(host), guid(), Build.MODEL, log::log) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    log.log("Versuch $attempt/3 fehlgeschlagen: ${e.javaClass.simpleName}: ${e.message}")
                    if (attempt < 3) delay(3000)
                }
            }
            log.log("Kamera antwortet nicht – ggf. hängt eine alte Sitzung: WLAN an der Kamera aus/an")
            null
        }
    }

    /** Stable per-install GUID; the camera remembers it after the first pairing confirmation. */
    private fun guid(): ByteArray {
        val p = getPreferences(MODE_PRIVATE)
        val g = p.getString("guid", null) ?: UUID.randomUUID().toString().replace("-", "").also { p.edit().putString("guid", it).apply() }
        return g.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    /** One session per connection: connect once, then switch between live view and the RAW list via [cmds] without reconnecting. */
    private fun run(wifi: Boolean, open: suspend () -> PtpTransport?) {
        val old = job
        job = scope.launch {
            old?.cancelAndJoin() // previous run must finish its camera cleanup first
            try {
                val t = open() ?: return@launch
                t.use {
                    val s = PtpSession(it, log::packet)
                    val cam = EosCamera(s, log::log, wifi)
                    try {
                        s.openSession()
                        val model = s.deviceInfo().model
                        log.log("$model verbunden")
                        cam.enterRemote()
                        val q = Channel<Int>(Channel.UNLIMITED); cmds = q
                        setConnected(true, model, if (wifi) "WLAN" else "USB")
                        while (true) {
                            val c = receiveKeepAlive(q, cam)
                            val sub = Job(coroutineContext[Job]).also { j -> screenJob = j }
                            try {
                                withContext(sub) {
                                    if (c == TRANSFER) { show(TRANSFER); runTransfer(s, cam) }
                                    else {
                                        activeCam = cam; cx = -1
                                        cam.start()
                                        LiveViewPipeline(cam, store, { gl.requestRender() }, log::log).run { log.quiet = true; show(LIVE) }
                                    }
                                }
                            } catch (e: CancellationException) { if (!isActive) throw e // only the screen was cancelled ("Zurück")
                            } catch (e: PtpException) { log.log("Fehler: $e")
                            } finally {
                                activeCam = null; log.quiet = false
                                if (c == LIVE) cam.leaveLive()
                                show(LANDING)
                            }
                        }
                    } catch (e: CancellationException) { throw e
                    } catch (e: Exception) { log.log("Fehler: $e")
                    } finally {
                        withContext(NonCancellable) {
                            cmds = null; activeCam = null; log.quiet = false
                            setConnected(false)
                            if (wifi) cam.stopWifi() // the camera then shuts its Wi-Fi off itself, as with Camera Connect
                            else { cam.stop(); try { s.closeSession() } catch (e: Exception) { log.log("CloseSession: $e") } }
                            log.log("Sitzung beendet")
                        }
                    }
                }
            } finally { show(LANDING) }
        }
    }

    private fun share() {
        val f = File(cacheDir, "logs").apply { mkdirs() }.resolve("focusfeed-log.txt").also(log::writeTo)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Log teilen"))
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val uri = data?.data ?: return
        if (req != PICK_IMAGE || res != RESULT_OK) return
        try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, opts) }
            opts.inSampleSize = maxOf(1, opts.outWidth / 800); opts.inJustDecodeBounds = false
            val bmp = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, opts) } ?: return
            File(filesDir, "camera.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            camImage.setImageBitmap(bmp)
        } catch (e: Exception) { log.log("Bild laden fehlgeschlagen: $e") }
    }

    override fun onDestroy() { scope.cancel(); unregisterReceiver(permReceiver); super.onDestroy() }

    companion object { const val PICK_IMAGE = 7; const val LANDING = 0; const val LIVE = 1; const val TRANSFER = 2
        const val ACTION_PERM = "app.canonlv.USB_PERMISSION" }
}

/** Grid cell that is as tall as it is wide. */
private class Square(c: Context) : FrameLayout(c) {
    override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, w)
}

/** Rule-of-thirds grid drawn over the image area only (computed from the renderer's draw rectangle). */
private class GridOverlay(c: Context, private val r: LiveViewRenderer, private val hidden: () -> Boolean) : View(c) {
    var on = false
    private val paint = android.graphics.Paint().apply { color = 0xAAFFFFFF.toInt(); strokeWidth = resources.displayMetrics.density * 1.2f }
    override fun onDraw(cv: android.graphics.Canvas) {
        if (!on || hidden()) return
        val w = width.toFloat(); val h = height.toFloat()
        val l = w / 2 * (1 - r.dispSx); val rr = w - l; val t = h / 2 * (1 - r.dispSy); val b = h - t // unclamped: in fill mode the true thirds extend off-screen
        for (i in 1..2) {
            val x = l + (rr - l) * i / 3; val y = t + (b - t) * i / 3
            cv.drawLine(x, t, x, b, paint); cv.drawLine(l, y, rr, y, paint)
        }
    }
}

package org.silbato.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.util.TypedValue
import android.view.MotionEvent
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.util.Size
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.silbato.core.MatchReport
import org.silbato.core.PlateMatcher
import org.silbato.core.SightingTracker
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Live scanning screen. Mount the phone facing the road; no interaction is needed while driving.
 *
 * Pipeline per frame: camera -> PlateReader -> PlateMatcher -> (non-match: dropped) -> SightingTracker -> alert.
 *
 * On screen: corner brackets on every plate the detector finds (white), red for listed plates,
 * a status line top-left, and a button column on the right (Stop, Self-test). All controls sit on
 * translucent backgrounds and are padded away from screen edges and camera cutouts.
 */
class ScanActivity : AppCompatActivity() {

    private lateinit var settings: Settings
    private lateinit var store: Store
    private lateinit var alerts: Alerts
    private lateinit var matcher: PlateMatcher
    private lateinit var banner: TextView
    private lateinit var status: TextView
    private lateinit var plateOverlay: PlateOverlay
    private var reader: PlateReader? = null
    private val tracker = SightingTracker(SightingTracker.Config())
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastLocation: Location? = null
    private var listSize = 0
    private var testMode = false
    private var camera: Camera? = null

    // On-screen scan counters. In memory only, reset every time the scan screen opens, never written anywhere.
    // "Plates seen" counts distinct boxes (a box that doesn't overlap any box from the previous frames),
    // so it says nothing about which plates they were.
    private val framesSeen = AtomicInteger()
    private val platesSeen = AtomicInteger()
    private val readErrors = AtomicInteger()
    @Volatile private var exportCount = 0   // matches waiting on the phone to export, refreshed after each alert
    private var showDetails = false
    @Volatile private var lastError = ""
    // Brief de-duplication memory: salted hashes of recently read plates, dropped after RECENT_MILLIS.
    // Lives in memory only and holds no plate text, just enough to avoid counting one plate many times.
    private val recentReads = HashMap<Int, Long>()
    private val salt = java.util.Random().nextInt()
    private var lastStatusAt = 0L
    private var statusLocked = false

    /** One plate followed across frames. Counted only once it has been seen in several frames. */
    private class Track(var rect: RectF, var at: Long) {
        val vel = FloatArray(4)          // edge speeds, frame px per ms
        var hits = 1
        var counted = false
        var key: Int? = null             // salted hash of a confident read, never the text
        var state = PlateOverlay.State.SEEN
    }
    private val tracks = ArrayList<Track>()
    private var lastFrameAt = 0L
    private var emaFrameMs = 0f
    private var emaWorkMs = 0f
    private var emaDetMs = 0f
    private var emaReadMs = 0f
    private lateinit var simpleImg: ImageView
    private lateinit var previewView: PreviewView
    @Volatile private var simpleOn = false

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private val scrim = Color.argb(70, 0, 0, 0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        settings = Settings(this); store = Store(this); alerts = Alerts(this)

        // With no list turned on this is a test scan: plates are found, read and counted, nothing can match.
        val loaded = store.loadWatchlist()
        testMode = loaded == null
        val list = loaded ?: org.silbato.core.Watchlist.combine(emptyList())
        matcher = PlateMatcher(list, settings.nearMatching)
        listSize = list.size()
        exportCount = store.pendingMatches(settings.retentionHours).size

        val preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        plateOverlay = PlateOverlay(this)
        previewView = preview
        simpleImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Color.BLACK); visibility = ImageView.GONE
        }
        val tapToFocus = android.view.View.OnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) focusAt(preview, e.x, e.y)
            true
        }
        preview.setOnTouchListener(tapToFocus)
        simpleImg.setOnTouchListener(tapToFocus)

        // Controls layer: padded by system bars and the camera cutout so nothing is clipped.
        val controls = FrameLayout(this)
        ViewCompat.setOnApplyWindowInsetsListener(controls) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(i.left + dp(20), i.top + dp(16), i.right + dp(20), i.bottom + dp(16))
            insets
        }

        status = TextView(this).apply {
            setTextColor(Color.WHITE); setBackgroundColor(scrim); setShadowLayer(4f, 0f, 0f, Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            text = idleStatus()
            setOnClickListener { showDetails = !showDetails; text = idleStatus() }
        }
        controls.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))

        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        side.addView(sideButton("Stop") { finish() })
        lateinit var boostBtn: Button
        boostBtn = sideButton(if (settings.boost) "Boost: on" else "Boost: off") {
            settings.boost = !settings.boost
            reader?.boost = settings.boost
            boostBtn.text = if (settings.boost) "Boost: on" else "Boost: off"
            flash(if (settings.boost) "Contrast boost on" else "Contrast boost off")
        }
        side.addView(boostBtn)
        side.addView(sideButton("Simple view") { toggleSimpleView() })
        side.addView(sideButton("Auto focus") { releaseFocus() })
        side.addView(sideButton("Self-test") { runSelfTest() })
        controls.addView(side, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL))

        banner = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f); setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(220, 200, 30, 30)); setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = TextView.GONE
        }
        controls.addView(banner, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        setContentView(FrameLayout(this).apply {
            addView(preview); addView(simpleImg); addView(plateOverlay); addView(controls)
        })

        reader = runCatching { OnnxPlateReader(this) }.getOrElse {
            status.text = "Plate models missing. See docs/MODELS.md"
            null
        }
        reader?.boost = settings.boost
        if (settings.simpleView) setSimpleView(true)
        startCamera(preview)
        startLocation()
    }

    /** "12 seen · 0 to export · 3 on list". Tap the line for frames, speed and any reader errors. */
    private fun idleStatus(): String {
        val short = if (testMode) "TEST SCAN · ${platesSeen.get()} seen · load a list for real matching"
                    else "${platesSeen.get()} seen · $exportCount to export · $listSize on list"
        val errors = if (readErrors.get() > 0) "\nReader error: $lastError" else ""
        if (!showDetails) return short + errors
        val fps = if (emaFrameMs > 0f) "%.1f fps (%d ms: find %d, read %d) %s".format(1000f / emaFrameMs, emaWorkMs.toInt(), emaDetMs.toInt(), emaReadMs.toInt(), reader?.engine ?: "") else "starting"
        return "$short\n${framesSeen.get()} frames · $fps$errors"
    }

    /** Mostly see-through button: faint dark tint, thin light outline, text shadow for legibility. */
    private fun sideButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; setTextColor(Color.WHITE); isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
        background = GradientDrawable().apply {
            setColor(Color.argb(40, 0, 0, 0))
            setStroke(dp(1), Color.argb(120, 255, 255, 255))
            cornerRadius = dp(10).toFloat()
        }
        stateListAnimator = null
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(112), dp(38)).apply { bottomMargin = dp(6) }
    }

    private fun startCamera(previewView: PreviewView) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
            val analysis = ImageAnalysis.Builder()
                // 1920x1080 gives distant plates many more pixels than the 640x480 default.
                .setResolutionSelector(ResolutionSelector.Builder()
                    .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build())
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(analysisExecutor, ::analyze)
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    /** Tap to focus and hold: lock focus on the road so the dashboard doesn't steal it. */
    private fun focusAt(view: PreviewView, x: Float, y: Float) {
        val cam = camera ?: return
        val point = view.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .disableAutoCancel() // stays locked until "Auto focus" is pressed
            .build()
        cam.cameraControl.startFocusAndMetering(action)
        flash("Focus locked here. Tap Auto focus to release.")
    }

    private fun toggleSimpleView() {
        settings.simpleView = !settings.simpleView
        setSimpleView(settings.simpleView)
        flash(if (settings.simpleView) "Simple view: black-and-white copy of what is analyzed" else "Live camera view")
    }

    /** Simple view shows the exact frame being analyzed, so brackets land on the plates with no lag. */
    private fun setSimpleView(on: Boolean) {
        simpleOn = on
        previewView.visibility = if (on) android.view.View.INVISIBLE else android.view.View.VISIBLE
        simpleImg.visibility = if (on) ImageView.VISIBLE else ImageView.GONE
    }

    /**
     * Black-and-white copy of the frame being analyzed. With Boost on it gets the same brightness stretch and
     * shadow lift the plate finder gets, so switching Boost changes this whole view.
     */
    private fun publishSimple(frame: Bitmap) {
        val tw = 320; val th = (frame.height * tw / frame.width).coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(frame, tw, th, false)
        val px = IntArray(tw * th); small.getPixels(px, 0, tw, 0, 0, tw, th); small.recycle()
        val g = IntArray(px.size) {
            val p = px[it]
            (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
        }
        var lut = IntArray(256) { it }
        if (settings.boost) {
            val hist = IntArray(256); for (v in g) hist[v]++
            var acc = 0; var lo = 0; var hi = 255; var gotLo = false
            for (i in 0..255) {
                acc += hist[i]
                if (!gotLo && acc >= g.size * 0.01) { lo = i; gotLo = true }
                if (acc >= g.size * 0.995) { hi = i; break }
            }
            if (hi - lo < 90) { val c = (lo + hi) / 2; lo = (c - 45).coerceAtLeast(0); hi = (lo + 90).coerceAtMost(255) }
            val range = maxOf(hi - lo, 1).toDouble()
            lut = IntArray(256) { i -> (Math.pow(((i - lo) / range).coerceIn(0.0, 1.0), 0.8) * 255.0).toInt().coerceIn(0, 255) }
        }
        for (i in px.indices) { val v = lut[g[i]]; px[i] = 0xFF000000.toInt() or (v shl 16) or (v shl 8) or v }
        val out = Bitmap.createBitmap(px, tw, th, Bitmap.Config.ARGB_8888)
        main.post { simpleImg.setImageBitmap(out) }
    }

    private fun releaseFocus() {
        camera?.cameraControl?.cancelFocusAndMetering()
        flash("Auto focus on")
    }

    private fun flash(msg: String, millis: Long = 3000) {
        statusLocked = true
        status.text = msg
        main.postDelayed({ statusLocked = false; status.text = idleStatus() }, millis)
    }

    private fun analyze(image: ImageProxy) {
        val r = reader
        if (r == null) { image.close(); return }
        val t0 = SystemClock.uptimeMillis()
        var frame = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        image.close()
        if (rotation != 0) {
            val rotated = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height,
                Matrix().apply { postRotate(rotation.toFloat()) }, true)
            frame.recycle(); frame = rotated
        }
        val w = frame.width; val h = frame.height
        if (simpleOn) publishSimple(frame)

        // Stage 1: find plates and draw brackets straight away, before any text is read.
        val found = try { r.detectBoxes(frame) } catch (t: Throwable) {
            readErrors.incrementAndGet(); lastError = (t.message ?: t.javaClass.simpleName).take(60); emptyList()
        }
        // Plates are wider than tall; drop boxes of other shapes and specks too small to read.
        val plausible = found.filter { it.height() > 0 && it.width() / it.height().toFloat() in 1.2f..7f && it.width() >= 12 }
        val tDet = SystemClock.uptimeMillis()
        val now = tDet
        tracks.removeAll { now - it.at > 3000 }
        recentReads.values.removeAll { now - it > RECENT_MILLIS }

        // Follow each box from frame to frame so one plate stays one track.
        val used = HashSet<Track>()
        val items = ArrayList<Pair<Rect, Track>>(plausible.size)
        for (box in plausible) {
            val rect = RectF(box)
            var best: Track? = null; var bestOv = 0.1f
            for (t in tracks) {
                if (t in used) continue
                val age = minOf(now - t.at, 600L).toFloat()
                val predicted = RectF(t.rect.left + t.vel[0] * age, t.rect.top + t.vel[1] * age,
                    t.rect.right + t.vel[2] * age, t.rect.bottom + t.vel[3] * age)
                val ov = overlapRatio(predicted, rect)
                if (ov > bestOv) { bestOv = ov; best = t }
            }
            val tr = best?.also {
                val dt = (now - it.at).toFloat()
                if (dt in 1f..800f) {
                    it.vel[0] = 0.5f * it.vel[0] + 0.5f * (rect.left - it.rect.left) / dt
                    it.vel[1] = 0.5f * it.vel[1] + 0.5f * (rect.top - it.rect.top) / dt
                    it.vel[2] = 0.5f * it.vel[2] + 0.5f * (rect.right - it.rect.right) / dt
                    it.vel[3] = 0.5f * it.vel[3] + 0.5f * (rect.bottom - it.rect.bottom) / dt
                }
                it.rect = rect; it.at = now; it.hits++
            } ?: Track(rect, now).also { tracks.add(it) }
            used.add(tr); items.add(box to tr)
        }
        fun draw() = plateOverlay.update(w, h,
            items.map { (b, t) -> PlateOverlay.Box(RectF(b), t.state, t.vel.copyOf()) }, t0)
        draw()

        // Stage 2: read each plate, then refresh the brackets with their colors.
        // Read the biggest (nearest) plates first, at most 6 per frame, so a busy road can't stall the loop.
        for ((box, tr) in items.sortedByDescending { it.first.width() * it.first.height() }.take(6)) {
            val read = try { r.readBox(frame, box) } catch (t: Throwable) {
                readErrors.incrementAndGet(); lastError = (t.message ?: t.javaClass.simpleName).take(60); PlateRead("", 0f, box)
            }
            // FIXED PRIVACY RULE: a read that does not match the watchlist is drawn as a bare bracket
            // and then forgotten. Its text is not logged, stored, or sent. The only trace is a salted hash
            // in recentReads for a few seconds so the on-screen count doesn't double count.
            // Do not add any branch that keeps it longer.
            val readable = read.text.isNotEmpty()
            val match = if (readable) matcher.match(read.text) else null
            val seen = when {
                match != null -> PlateOverlay.State.LISTED
                readable && read.confidence >= CLEAR_CONFIDENCE -> PlateOverlay.State.CLEAR
                else -> PlateOverlay.State.SEEN
            }
            if (seen.ordinal > tr.state.ordinal) tr.state = seen // colors only move up: yellow, green, red
            if (match != null && tracker.offer(match, read.confidence, System.currentTimeMillis())) {
                val nowWall = System.currentTimeMillis(); main.post { raise(match, nowWall) }
            }
            if (readable && read.confidence >= 0.6f) {
                tr.key = ("$salt:" + org.silbato.core.PlateNormalizer.canonical(
                    org.silbato.core.PlateNormalizer.normalize(read.text))).hashCode()
            }
            // Count a plate once, from its first frame (at low frame rates a passing plate is rarely
            // caught twice), and only if it isn't a plate that was already counted in the last few seconds.
            if (!tr.counted) {
                tr.counted = true
                val k = tr.key
                if (k == null || !recentReads.containsKey(k)) platesSeen.incrementAndGet()
                if (k != null) recentReads[k] = now
            } else if (tr.counted) tr.key?.let { recentReads[it] = now }
        }
        val tRead = SystemClock.uptimeMillis()
        frame.recycle() // the frame itself is never written anywhere
        framesSeen.incrementAndGet()
        draw()

        val done = SystemClock.uptimeMillis()
        if (lastFrameAt != 0L) emaFrameMs = if (emaFrameMs == 0f) (t0 - lastFrameAt).toFloat() else 0.8f * emaFrameMs + 0.2f * (t0 - lastFrameAt)
        lastFrameAt = t0
        emaDetMs = if (emaDetMs == 0f) (tDet - t0).toFloat() else 0.8f * emaDetMs + 0.2f * (tDet - t0)
        emaReadMs = if (emaReadMs == 0f) (tRead - tDet).toFloat() else 0.8f * emaReadMs + 0.2f * (tRead - tDet)
        emaWorkMs = if (emaWorkMs == 0f) (done - t0).toFloat() else 0.8f * emaWorkMs + 0.2f * (done - t0)
        if (done - lastStatusAt > 400) {
            lastStatusAt = done
            main.post { if (!statusLocked && reader != null) status.text = idleStatus() }
        }
    }

    private companion object {
        const val RECENT_MILLIS = 8000L
        const val CLEAR_CONFIDENCE = 0.8f
    }

    private fun overlapRatio(a: RectF, b: RectF): Float {
        val l = maxOf(a.left, b.left); val t = maxOf(a.top, b.top)
        val r = minOf(a.right, b.right); val bt = minOf(a.bottom, b.bottom)
        if (r <= l || bt <= t) return 0f
        val inter = (r - l) * (bt - t)
        return inter / (a.width() * a.height() + b.width() * b.height() - inter)
    }

    private fun raise(m: PlateMatcher.Match, now: Long, saveReport: Boolean = true) {
        val dest = settings.destination
        if (dest != AlertDestination.VERIFIER) {
            alerts.driverAlert()
            banner.text = "POSSIBLE MATCH\n${m.entry.rawPlate}" + m.entry.describe().let { if (it.isEmpty()) "" else "\n$it" }
            banner.visibility = TextView.VISIBLE
            main.postDelayed({ banner.visibility = TextView.GONE }, 8000)
        }
        if (saveReport && dest != AlertDestination.DRIVER) {
            val loc = lastLocation
            val report = MatchReport.text(m, now, settings.locationPolicy, loc?.latitude, loc?.longitude)
            val area = if (loc != null && settings.locationPolicy != org.silbato.core.LocationPolicy.NONE)
                settings.locationPolicy.format(loc.latitude, loc.longitude) else ""
            store.addMatch(Store.PendingMatch(now, m.entry.plate, report, m.entry.listName, m.entry.rawPlate,
                m.strength.name, area, m.entry.describe(), m.entry.confirmed ?: ""))
            exportCount = store.pendingMatches(settings.retentionHours).size
        }
    }

    /**
     * Test without printing anything: draws the first plate on the list as an image, reads it with the
     * OCR model, matches it, and fires the driver alert. Nothing is saved or queued for the verifier.
     */
    private fun runSelfTest() {
        val r = reader ?: run { status.text = "Self-test: plate models missing"; return }
        val target = store.loadWatchlist()?.entries?.firstOrNull()?.plate ?: "TEST123"
        statusLocked = true; status.text = "Self-test running..."
        analysisExecutor.execute {
            val bmp = Bitmap.createBitmap(640, 200, Bitmap.Config.ARGB_8888)
            Canvas(bmp).apply {
                drawColor(Color.WHITE)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK; typeface = Typeface.DEFAULT_BOLD; textSize = 120f; textAlign = Paint.Align.CENTER
                }
                drawText(target, 320f, 140f, p)
            }
            val read = runCatching { r.readCrop(bmp) }.getOrNull()
            bmp.recycle()
            val match = read?.let { matcher.match(it.text) }
            main.post {
                status.text = when {
                    read == null -> "Self-test: could not read the test plate"
                    testMode -> "Self-test: read \"${read.text}\" (test scan, no list to match)"
                    match == null -> "Self-test: read \"${read.text}\" but it did not match the list"
                    else -> "Self-test passed: read \"${read.text}\", matched the list"
                }
                if (match != null) raise(match, System.currentTimeMillis(), saveReport = false)
                main.postDelayed({ statusLocked = false; status.text = idleStatus() }, 6000)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        if (settings.locationPolicy == org.silbato.core.LocationPolicy.NONE) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        // Platform LocationManager, not Google's fused provider, so it works without Play Services.
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val listener = LocationListener { lastLocation = it }
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000L, 25f, listener, Looper.getMainLooper())
        locationStopper = { lm.removeUpdates(listener) }
    }
    private var locationStopper: (() -> Unit)? = null

    override fun onDestroy() {
        super.onDestroy()
        locationStopper?.invoke()
        analysisExecutor.shutdown()
        reader?.close()
        if (::alerts.isInitialized) alerts.release()
    }
}

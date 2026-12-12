package org.silbato.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.MotionEvent
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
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
    private var camera: Camera? = null

    // On-screen scan counters. In memory only, reset every time the scan screen opens, never written anywhere.
    // "Plates seen" counts distinct boxes (a box that doesn't overlap any box from the previous frames),
    // so it says nothing about which plates they were.
    private val framesSeen = AtomicInteger()
    private val platesSeen = AtomicInteger()
    private val readErrors = AtomicInteger()
    @Volatile private var lastError = ""
    private var prevBoxes: List<RectF> = emptyList()
    private var prevAt = 0L
    // Brief de-duplication memory: salted hashes of recently read plates, dropped after RECENT_MILLIS.
    // Lives in memory only and holds no plate text, just enough to avoid counting one plate many times.
    private val recentReads = HashMap<Int, Long>()
    private val salt = java.util.Random().nextInt()
    private var lastStatusAt = 0L
    private var statusLocked = false

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private val scrim = Color.argb(70, 0, 0, 0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        settings = Settings(this); store = Store(this); alerts = Alerts(this)

        val list = store.loadWatchlist() ?: run { finish(); return }
        matcher = PlateMatcher(list, settings.nearMatching)
        listSize = list.size()

        val preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        plateOverlay = PlateOverlay(this)
        preview.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) focusAt(preview, e.x, e.y)
            true
        }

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
            addView(preview); addView(plateOverlay); addView(controls)
        })

        reader = runCatching { OnnxPlateReader(this) }.getOrElse {
            status.text = "Plate models missing. See docs/MODELS.md"
            null
        }
        reader?.boost = settings.boost
        startCamera(preview)
        startLocation()
    }

    private fun idleStatus(): String {
        val base = "Scanning · ${framesSeen.get()} frames · ${platesSeen.get()} plates seen · $listSize on list"
        return if (readErrors.get() > 0) "$base\nReader errors: ${readErrors.get()} ($lastError)" else base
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
        layoutParams = LinearLayout.LayoutParams(dp(104), dp(44)).apply { bottomMargin = dp(10) }
    }

    private fun startCamera(previewView: PreviewView) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
            val analysis = ImageAnalysis.Builder()
                // 1280x720 gives distant plates more pixels than the 640x480 default.
                .setResolutionSelector(ResolutionSelector.Builder()
                    .setResolutionStrategy(ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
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
        var frame = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        image.close()
        if (rotation != 0) {
            val rotated = Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height,
                Matrix().apply { postRotate(rotation.toFloat()) }, true)
            frame.recycle(); frame = rotated
        }
        val reads = try { r.read(frame) } catch (t: Throwable) {
            readErrors.incrementAndGet(); lastError = (t.message ?: t.javaClass.simpleName).take(60); emptyList()
        }
        val w = frame.width; val h = frame.height
        frame.recycle() // the frame itself is never written anywhere
        val now = System.currentTimeMillis()
        framesSeen.incrementAndGet()

        recentReads.values.removeAll { now - it > RECENT_MILLIS }
        val boxes = ArrayList<PlateOverlay.Box>(reads.size)
        val rects = ArrayList<RectF>(reads.size)
        val recentBoxes = if (now - prevAt < 1500) prevBoxes else emptyList()
        for (read in reads) {
            // FIXED PRIVACY RULE: a read that does not match the watchlist is drawn as a bare bracket
            // for half a second and then forgotten. Its text is not logged, stored, or sent. The only trace is
            // a salted hash in recentReads for a few seconds so the on-screen count doesn't double count.
            // Do not add any branch that keeps it longer.
            val rect = RectF(read.box)
            rects.add(rect)
            val readable = read.text.isNotEmpty()
            val match = if (readable) matcher.match(read.text) else null
            val state = when {
                match != null -> PlateOverlay.State.LISTED
                readable && read.confidence >= CLEAR_CONFIDENCE -> PlateOverlay.State.CLEAR
                else -> PlateOverlay.State.SEEN
            }
            boxes.add(PlateOverlay.Box(rect, state))
            if (match != null && tracker.offer(match, read.confidence, now)) main.post { raise(match, now) }

            // Count a plate once: it must not overlap a recent box AND (if readable) not match a recent read.
            val sameSpot = recentBoxes.any { overlapRatio(it, rect) > 0.2f }
            val key = if (readable) ("$salt:" + org.silbato.core.PlateNormalizer.canonical(
                org.silbato.core.PlateNormalizer.normalize(read.text))).hashCode() else null
            val sameText = key != null && recentReads.containsKey(key)
            if (!sameSpot && !sameText) platesSeen.incrementAndGet()
            if (key != null) recentReads[key] = now
        }
        if (rects.isNotEmpty()) { prevBoxes = rects; prevAt = now }
        plateOverlay.update(w, h, boxes)
        if (now - lastStatusAt > 400) {
            lastStatusAt = now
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
                m.strength.name, area, m.entry.describe()))
        }
    }

    /**
     * Test without printing anything: draws the first plate on the list as an image, reads it with the
     * OCR model, matches it, and fires the driver alert. Nothing is saved or queued for the verifier.
     */
    private fun runSelfTest() {
        val r = reader ?: run { status.text = "Self-test: plate models missing"; return }
        val target = store.loadWatchlist()?.entries?.firstOrNull() ?: return
        statusLocked = true; status.text = "Self-test running..."
        analysisExecutor.execute {
            val bmp = Bitmap.createBitmap(640, 200, Bitmap.Config.ARGB_8888)
            Canvas(bmp).apply {
                drawColor(Color.WHITE)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK; typeface = Typeface.DEFAULT_BOLD; textSize = 120f; textAlign = Paint.Align.CENTER
                }
                drawText(target.plate, 320f, 140f, p)
            }
            val read = runCatching { r.readCrop(bmp) }.getOrNull()
            bmp.recycle()
            val match = read?.let { matcher.match(it.text) }
            main.post {
                status.text = when {
                    read == null -> "Self-test: could not read the test plate"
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

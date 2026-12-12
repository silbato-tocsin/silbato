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

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private val scrim = Color.argb(150, 0, 0, 0)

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
            setTextColor(Color.WHITE); setBackgroundColor(scrim)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            text = idleStatus()
        }
        controls.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))

        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        side.addView(sideButton("Stop") { finish() })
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
        startCamera(preview)
        startLocation()
    }

    private fun idleStatus() = "Scanning  ·  $listSize plates on list  ·  non-matches are never saved"

    private fun sideButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; setTextColor(Color.WHITE); isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setBackgroundColor(scrim)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(120), dp(52)).apply { bottomMargin = dp(12) }
    }

    private fun startCamera(previewView: PreviewView) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
            val analysis = ImageAnalysis.Builder()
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

    private fun flash(msg: String) {
        status.text = msg
        main.postDelayed({ status.text = idleStatus() }, 3000)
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
        val reads = runCatching { r.read(frame) }.getOrDefault(emptyList())
        val w = frame.width; val h = frame.height
        frame.recycle() // the frame itself is never written anywhere
        val now = System.currentTimeMillis()

        val boxes = ArrayList<PlateOverlay.Box>(reads.size)
        for (read in reads) {
            // FIXED PRIVACY RULE: a read that does not match the watchlist is drawn as a bare bracket
            // for half a second and then forgotten. Its text is not logged, counted, stored, or sent.
            // Do not add any branch that keeps it.
            val match = matcher.match(read.text)
            boxes.add(PlateOverlay.Box(RectF(read.box), match != null))
            if (match != null && tracker.offer(match, read.confidence, now)) main.post { raise(match, now) }
        }
        plateOverlay.update(w, h, boxes)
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
            store.addMatch(Store.PendingMatch(now, m.entry.plate, report))
        }
    }

    /**
     * Test without printing anything: draws the first plate on the list as an image, reads it with the
     * OCR model, matches it, and fires the driver alert. Nothing is saved or queued for the verifier.
     */
    private fun runSelfTest() {
        val r = reader ?: run { status.text = "Self-test: plate models missing"; return }
        val target = store.loadWatchlist()?.entries?.firstOrNull() ?: return
        status.text = "Self-test running..."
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
                main.postDelayed({ status.text = idleStatus() }, 6000)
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

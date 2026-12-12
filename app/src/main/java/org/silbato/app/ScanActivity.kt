package org.silbato.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import org.silbato.core.MatchReport
import org.silbato.core.PlateMatcher
import org.silbato.core.SightingTracker
import java.util.concurrent.Executors

/**
 * Live scanning screen. Mount the phone facing the road; no interaction is needed while driving.
 *
 * Pipeline per frame: camera -> PlateReader -> PlateMatcher -> (non-match: dropped) -> SightingTracker -> alert.
 */
class ScanActivity : AppCompatActivity() {

    private lateinit var settings: Settings
    private lateinit var store: Store
    private lateinit var alerts: Alerts
    private lateinit var matcher: PlateMatcher
    private lateinit var banner: TextView
    private var reader: PlateReader? = null
    private val tracker = SightingTracker(SightingTracker.Config())
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastLocation: Location? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this); store = Store(this); alerts = Alerts(this)

        val list = store.loadWatchlist() ?: run { finish(); return }
        matcher = PlateMatcher(list, settings.nearMatching)

        val preview = PreviewView(this)
        banner = TextView(this).apply {
            textSize = 34f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(230, 200, 30, 30)); setPadding(32, 48, 32, 48)
            visibility = TextView.GONE
        }
        val status = TextView(this).apply {
            text = "Silbato scanning · ${list.size()} plates loaded · nothing else is saved"
            setTextColor(Color.WHITE); setBackgroundColor(Color.argb(140, 0, 0, 0)); setPadding(24, 12, 24, 12)
        }
        setContentView(FrameLayout(this).apply {
            addView(preview)
            addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
            addView(banner, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        })

        reader = runCatching { OnnxPlateReader(this) }.getOrElse {
            status.text = "Plate models missing. See docs/MODELS.md"
            null
        }
        startCamera(preview)
        startLocation()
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
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(image: ImageProxy) {
        val r = reader
        if (r == null) { image.close(); return }
        val frame = image.toBitmap()
        image.close()
        val reads = runCatching { r.read(frame) }.getOrDefault(emptyList())
        frame.recycle() // the frame itself is never written anywhere
        val now = System.currentTimeMillis()
        for (read in reads) onPlateRead(read.text, read.confidence, now)
    }

    /**
     * FIXED PRIVACY RULE: a read that does not match the watchlist ends here. It is not logged,
     * counted, stored, or sent. Do not add any branch that keeps it.
     */
    private fun onPlateRead(text: String, confidence: Float, now: Long) {
        val match = matcher.match(text) ?: return
        if (!tracker.offer(match, confidence, now)) return
        main.post { raise(match, now) }
    }

    private fun raise(m: PlateMatcher.Match, now: Long) {
        val dest = settings.destination
        if (dest != AlertDestination.VERIFIER) {
            alerts.driverAlert()
            banner.text = "POSSIBLE MATCH\n${m.entry.rawPlate}" + m.entry.describe().let { if (it.isEmpty()) "" else "\n$it" }
            banner.visibility = TextView.VISIBLE
            main.postDelayed({ banner.visibility = TextView.GONE }, 8000)
        }
        if (dest != AlertDestination.DRIVER) {
            val loc = lastLocation
            val report = MatchReport.text(m, now, settings.locationPolicy, loc?.latitude, loc?.longitude)
            store.addMatch(Store.PendingMatch(now, m.entry.plate, report))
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

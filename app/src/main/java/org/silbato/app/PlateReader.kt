package org.silbato.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** One plate read from one camera frame. Held in memory only, for the length of one frame. */
data class PlateRead(val text: String, val confidence: Float, val box: Rect)

interface PlateReader : AutoCloseable {
    /** Contrast boost for dim or washed-out scenes. See OnnxPlateReader. */
    var boost: Boolean

    /** When set, receives a small copy of the exact image the plate detector is given (after boost). */
    var debugSink: ((Bitmap) -> Unit)?

    /** Stage 1 only: where plates are in the frame. Fast, so brackets can be drawn right away. */
    fun detectBoxes(frame: Bitmap): List<Rect>

    /** Stage 2: read the characters inside one detected box. `text` is empty if unreadable. */
    fun readBox(frame: Bitmap, box: Rect): PlateRead

    fun read(frame: Bitmap): List<PlateRead> = detectBoxes(frame).map { readBox(frame, it) }

    /** Read characters from an image that is already just a plate (used by the self-test). */
    fun readCrop(crop: Bitmap): PlateRead?
}

/**
 * Two-stage on-device reader, fully offline:
 *   1. a YOLO plate detector finds plate boxes in the frame
 *   2. a small OCR model reads the characters in each box
 *
 * Built for the open models published with fast-alpr (open-image-models detector and fast-plate-ocr).
 * Model shapes and the character set come from app/src/main/assets/models/models.json so models can be
 * swapped without code changes. See docs/MODELS.md for how to fetch and convert them.
 *
 * Shapes verified against yolo-v9-t-640 and cct-xs-v2-global in Python. Not yet run on a device.
 */
class OnnxPlateReader(context: Context) : PlateReader {

    private val env = OrtEnvironment.getEnvironment()
    private val cfg = JSONObject(context.assets.open("models/models.json").bufferedReader().readText())
    private val det = cfg.getJSONObject("detector")
    private val ocr = cfg.getJSONObject("ocr")

    private fun options(threads: Int) = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }
    private val detSession: OrtSession = env.createSession(context.assets.open("models/" + det.getString("file")).readBytes(), options(4))
    private val ocrSession: OrtSession = env.createSession(context.assets.open("models/" + ocr.getString("file")).readBytes(), options(2))

    private val detSize = det.getInt("input_size")
    private val detThreshold = det.optDouble("score_threshold", 0.4).toFloat()
    private val ocrW = ocr.getInt("input_width")
    private val ocrH = ocr.getInt("input_height")
    private val ocrChannels = ocr.getInt("channels")
    private val alphabet = ocr.getString("alphabet")
    private val padChar = ocr.getString("pad_char")[0]
    private val slots = ocr.getInt("max_slots")

    override fun readBox(frame: Bitmap, box: Rect): PlateRead {
        val crop = Bitmap.createBitmap(frame, box.left, box.top, box.width(), box.height())
        val r = recognize(crop)
        crop.recycle()
        return r?.let { (text, conf) -> PlateRead(text, conf, box) } ?: PlateRead("", 0f, box)
    }

    override fun readCrop(crop: Bitmap): PlateRead? =
        recognize(crop)?.let { (text, conf) -> PlateRead(text, conf, Rect(0, 0, crop.width, crop.height)) }

    // ---- stage 1: detection (letterboxed square input, NCHW float 0..1, end-to-end NMS output) ----

    override fun detectBoxes(frame: Bitmap): List<Rect> {
        val scale = detSize.toFloat() / maxOf(frame.width, frame.height)
        val w = (frame.width * scale).toInt(); val h = (frame.height * scale).toInt()
        val padX = (detSize - w) / 2; val padY = (detSize - h) / 2
        val boxed = Bitmap.createBitmap(detSize, detSize, Bitmap.Config.ARGB_8888)
        Canvas(boxed).apply {
            drawColor(Color.rgb(114, 114, 114))
            drawBitmap(Bitmap.createScaledBitmap(frame, w, h, true), padX.toFloat(), padY.toFloat(), null)
        }
        val px = IntArray(detSize * detSize).also { boxed.getPixels(it, 0, detSize, 0, 0, detSize, detSize) }
        if (boost) boostDetectorPixels(px, padX, padY, w, h)
        emitDebug(px)
        val area = detSize * detSize
        val buf = FloatBuffer.allocate(3 * area)
        for (i in 0 until area) {
            val p = px[i]
            buf.put(i, ((p shr 16) and 0xFF) / 255f)
            buf.put(area + i, ((p shr 8) and 0xFF) / 255f)
            buf.put(2 * area + i, (p and 0xFF) / 255f)
        }
        val input = OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, detSize.toLong(), detSize.toLong()))
        val boxes = mutableListOf<Rect>()
        detSession.run(mapOf(detSession.inputNames.first() to input)).use { out ->
            @Suppress("UNCHECKED_CAST")
            val rows = out[0].value as Array<FloatArray> // [N, 7] = batch, x1, y1, x2, y2, class, score
            for (r in rows) {
                if (r[6] < detThreshold) continue
                val x1 = ((r[1] - padX) / scale).toInt().coerceIn(0, frame.width - 1)
                val y1 = ((r[2] - padY) / scale).toInt().coerceIn(0, frame.height - 1)
                val x2 = ((r[3] - padX) / scale).toInt().coerceIn(x1 + 1, frame.width)
                val y2 = ((r[4] - padY) / scale).toInt().coerceIn(y1 + 1, frame.height)
                boxes += Rect(x1, y1, x2, y2)
            }
        }
        input.close()
        return boxes
    }

    // ---- stage 2: OCR (NHWC uint8, fixed slots, softmax per slot over alphabet) ----

    @Volatile override var boost: Boolean = true
    @Volatile override var debugSink: ((Bitmap) -> Unit)? = null

    /** Downsample the detector's input to 160x160 for the on-screen inset. Skipped unless the inset is open. */
    private fun emitDebug(px: IntArray) {
        val sink = debugSink ?: return
        val n = 160; val step = detSize / n
        val out = IntArray(n * n) { i -> px[(i / n * step) * detSize + (i % n) * step] or 0xFF000000.toInt() }
        sink(Bitmap.createBitmap(out, n, n, Bitmap.Config.ARGB_8888))
    }

    /**
     * Reads the crop as captured, and (with boost on) also with its contrast stretched to the full range;
     * keeps whichever read is more confident. Stretching rescues dim and shaded plates but can amplify
     * noise on washed-out ones, so neither pass is trusted blindly.
     */
    private fun recognize(crop: Bitmap): Pair<String, Float>? {
        val img = Bitmap.createScaledBitmap(crop, ocrW, ocrH, true)
        val px = IntArray(ocrW * ocrH).also { img.getPixels(it, 0, ocrW, 0, 0, ocrW, ocrH) }
        val first = runOcr(px)
        if (!boost || (first != null && first.second >= 0.97f)) return first
        val stretched = stretchedCopy(px)?.let { runOcr(it) }
        return listOfNotNull(first, stretched).maxByOrNull { it.second }
    }

    private fun lum(p: Int) = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000

    /** Brightness at the given fractions of the histogram, e.g. 0.02 and 0.98. */
    private fun percentiles(hist: IntArray, total: Int, loFrac: Double, hiFrac: Double): Pair<Int, Int> {
        var acc = 0; var lo = 0; var hi = 255
        var gotLo = false
        for (i in 0..255) {
            acc += hist[i]
            if (!gotLo && acc >= total * loFrac) { lo = i; gotLo = true }
            if (acc >= total * hiFrac) { hi = i; break }
        }
        return lo to hi
    }

    private fun applyLut(px: IntArray, lut: IntArray) {
        for (i in px.indices) {
            val p = px[i]
            px[i] = (p and 0xFF000000.toInt()) or (lut[(p shr 16) and 0xFF] shl 16) or
                    (lut[(p shr 8) and 0xFF] shl 8) or lut[p and 0xFF]
        }
    }

    private fun lutFor(lo: Int, hi: Int, gamma: Double): IntArray {
        val range = maxOf(hi - lo, 1).toDouble()
        return IntArray(256) { i ->
            (Math.pow(((i - lo) / range).coerceIn(0.0, 1.0), gamma) * 255.0).toInt().coerceIn(0, 255)
        }
    }

    /** Full-range contrast stretch of a plate crop; null when the crop is flat (nothing to stretch). */
    private fun stretchedCopy(px: IntArray): IntArray? {
        val hist = IntArray(256); for (p in px) hist[lum(p)]++
        val (lo, hi) = percentiles(hist, px.size, 0.02, 0.98)
        if (hi - lo < 8) return null
        return px.copyOf().also { applyLut(it, lutFor(lo, hi, 1.0)) }
    }

    /**
     * Detector input boost: stretch brightness over the real image area (not the grey padding) and lift
     * shadows slightly, so dark car backs in bright scenes are easier to find. The stretch is capped so a
     * flat, noisy scene is not blown up.
     */
    private fun boostDetectorPixels(px: IntArray, padX: Int, padY: Int, w: Int, h: Int) {
        val hist = IntArray(256); var n = 0
        for (y in padY until (padY + h).coerceAtMost(detSize)) for (x in padX until (padX + w).coerceAtMost(detSize)) {
            hist[lum(px[y * detSize + x])]++; n++
        }
        if (n == 0) return
        var (lo, hi) = percentiles(hist, n, 0.01, 0.995)
        if (hi - lo < 90) { val c = (lo + hi) / 2; lo = (c - 45).coerceAtLeast(0); hi = (lo + 90).coerceAtMost(255) }
        applyLut(px, lutFor(lo, hi, 0.8))
    }

    private fun runOcr(px: IntArray): Pair<String, Float>? {
        val bytes = ByteBuffer.allocateDirect(ocrW * ocrH * ocrChannels).order(ByteOrder.nativeOrder())
        for (p in px) {
            val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
            if (ocrChannels == 1) bytes.put(((0.299 * r + 0.587 * g + 0.114 * b).toInt()).toByte())
            else { bytes.put(r.toByte()); bytes.put(g.toByte()); bytes.put(b.toByte()) }
        }
        bytes.rewind()
        val input = OnnxTensor.createTensor(env, bytes, longArrayOf(1, ocrH.toLong(), ocrW.toLong(), ocrChannels.toLong()),
            ai.onnxruntime.OnnxJavaType.UINT8)
        var result: Pair<String, Float>? = null
        ocrSession.run(mapOf(ocrSession.inputNames.first() to input)).use { out ->
            val flat = (out[0] as OnnxTensor).floatBuffer
            val sb = StringBuilder(); var minConf = 1f
            for (s in 0 until slots) {
                var best = 0; var bestP = -1f
                for (k in alphabet.indices) {
                    val p = flat.get(s * alphabet.length + k)
                    if (p > bestP) { bestP = p; best = k }
                }
                val ch = alphabet[best]
                if (ch != padChar) { sb.append(ch); minConf = minOf(minConf, bestP) }
            }
            if (sb.length >= 2) result = sb.toString() to minConf
        }
        input.close()
        return result
    }

    override fun close() { detSession.close(); ocrSession.close() }
}

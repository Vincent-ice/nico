package com.haecksenwerk.nico

import android.content.Context
import android.graphics.*
import android.view.*
import androidx.compose.ui.graphics.asAndroidBitmap
import com.haecksenwerk.nico.camera.FocusPeaking
import kotlin.math.*

internal data class MonitorFrame(val bitmap: Bitmap, val edges: Bitmap?, val zebra: Bitmap?, val bins: IntArray?)

internal fun renderFrame(jpeg: ByteArray, peak: Boolean, zebra: Boolean, histogram: Boolean): MonitorFrame? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
    if (bounds.outWidth < 1 || bounds.outHeight < 1) return null
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / sample > 3200) sample *= 2
    val image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size,
        BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    val edges = if (peak) FocusPeaking.computeOverlay(jpeg)?.asAndroidBitmap() else null
    val bins = if (histogram) IntArray(64) else null
    var stripe: Bitmap? = null
    if (histogram || zebra) {
        val w = min(480, image.width)
        val h = max(1, image.height * w / image.width)
        val small = Bitmap.createScaledBitmap(image, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val y = (54 * Color.red(c) + 183 * Color.green(c) + 19 * Color.blue(c)) shr 8
            if (bins != null) bins[y shr 2]++
            if (zebra) pixels[i] = if (y < 243) 0 else
                if ((i % w + i / w) % 10 < 5) 0xCE161619.toInt() else 0xEDFFCA58.toInt()
        }
        if (zebra) stripe = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
    return MonitorFrame(image, edges, stripe, bins)
}

internal class ScopeView(context: Context) : View(context) {
    var frame: MonitorFrame? = null
        set(value) { field = value; invalidate() }
    var ratio = 2f
    var guide = 0f
    var grid = false
    var histogram = false
    var peak = false
    var zebra = false
    var tap: () -> Unit = {}
    private val density = resources.displayMetrics.density
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var zoom = 1f
    private var dx = 0f
    private var dy = 0f
    var turnPage: (Int) -> Unit = {}
    private var startedZoomed = false
    private var downX = 0f
    private var downY = 0f
    private var pinched = false
    fun reset() { zoom = 1f; dx = 0f; dy = 0f; invalidate() }
    fun zoomed() = zoom > 1f
    private fun scaleAt(x: Float, y: Float, factor: Float) {
        val next = (zoom * factor).coerceIn(1f, 6f)
        val k = next / zoom
        dx = dx * k + (x - width / 2f) * (1 - k)
        dy = dy * k + (y - height / 2f) * (1 - k)
        zoom = next
        invalidate()
    }
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleAt(detector.focusX, detector.focusY, detector.scaleFactor)
            return true
        }
    }).apply { isQuickScaleEnabled = false }
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent) = performClick()
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoomed()) reset() else scaleAt(e.x, e.y, 2f)
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (!pinched && zoomed()) { dx -= distanceX; dy -= distanceY; invalidate() }
            return true
        }
    })
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = event.x
            downY = event.y
            pinched = false
            startedZoomed = zoomed()
        }
        if (event.pointerCount > 1) pinched = true
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP && !pinched && !startedZoomed && !zoomed()) {
            val delta = event.x - downX
            if (abs(delta) >= 48f * density && abs(delta) > abs(event.y - downY) * 1.4f)
                turnPage(if (delta < 0f) 1 else -1)
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); tap(); return true }
    override fun onDraw(canvas: Canvas) {
        val f = frame ?: return
        val aspect = f.bitmap.width.toFloat() * ratio / f.bitmap.height
        val w = min(width.toFloat(), height * aspect) * zoom
        val h = w / aspect
        val mx = max(0f, (w - width) / 2)
        val my = max(0f, (h - height) / 2)
        dx = dx.coerceIn(-mx, mx)
        dy = dy.coerceIn(-my, my)
        val x = width / 2f + dx
        val y = height / 2f + dy
        val r = RectF(x-w/2, y-h/2, x+w/2, y+h/2)
        pen.style = Paint.Style.FILL
        pen.color = Color.WHITE
        canvas.drawBitmap(f.bitmap, null, r, pen)
        if (zebra) f.zebra?.let { canvas.drawBitmap(it, null, r, pen) }
        if (peak) f.edges?.let { canvas.drawBitmap(it, null, r, pen) }
        if (guide > 0f) {
            val gw = min(w, h * guide)
            val gh = gw / guide
            val crop = RectF(x-gw/2, y-gh/2, x+gw/2, y+gh/2)
            canvas.save()
            canvas.clipRect(r)
            pen.color = 0xA8000000.toInt()
            canvas.drawRect(r.left, r.top, crop.left, r.bottom, pen)
            canvas.drawRect(crop.right, r.top, r.right, r.bottom, pen)
            canvas.drawRect(r.left, r.top, r.right, crop.top, pen)
            canvas.drawRect(r.left, crop.bottom, r.right, r.bottom, pen)
            pen.color = 0xE6FFCD75.toInt()
            pen.strokeWidth = density
            pen.style = Paint.Style.STROKE
            canvas.drawRect(crop, pen)
            canvas.restore()
            r.set(crop)
        }
        if (grid) {
            pen.strokeWidth = density * 0.7f
            pen.color = 0x90FFFFFF.toInt()
            for (i in 1..2) {
                val gx = r.left + r.width()*i/3
                val gy = r.top + r.height()*i/3
                canvas.drawLine(gx, r.top, gx, r.bottom, pen)
                canvas.drawLine(r.left, gy, r.right, gy, pen)
            }
        }
        pen.style = Paint.Style.FILL
        if (histogram && f.bins != null) {
            val d = density
            val left = width - 152*d
            val bottom = height - 62*d
            pen.color = 0xAC101215.toInt()
            canvas.drawRoundRect(left-6*d, bottom-62*d, left+134*d, bottom+6*d, 6*d, 6*d, pen)
            val maxBin = (f.bins.maxOrNull() ?: 1).coerceAtLeast(1)
            for (i in f.bins.indices) {
                pen.color = if (i >= 61) 0xFFFFC367.toInt() else 0xFFD8E6EB.toInt()
                val bh = 56*d*sqrt(f.bins[i].toFloat()/maxBin)
                canvas.drawRect(left+2*i*d, bottom-bh, left+2*(i+1)*d, bottom, pen)
            }
        }
    }
}

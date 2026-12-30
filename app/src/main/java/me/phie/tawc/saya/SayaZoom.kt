package me.phie.tawc.saya

import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import me.phie.tawc.compositor.NativeBridge

/**
 * The tab menu's 「画面を拡大・移動する」: while [on], touch on Saya's window
 * zooms and pans the view of it instead of reaching Chrome — two fingers
 * pinch, one drags, a double tap goes back to 1x. The zoom stays after the
 * mode ends, and touch then goes through it (the compositor's host view,
 * NativeBridge.nativeSetView). The tab menu is a page in that window, so "▢"
 * ends the mode instead of opening it, and it opens at 1x ([unzoom]).
 */
internal object SayaZoom {
    /** Main thread's. */
    var on = false

    private var view = ZoomView()
    private var detectors: Pair<ScaleGestureDetector, GestureDetector>? = null
    private var target: View? = null
    private var reset: (() -> Unit)? = null

    /** Back to 1x, as the tab menu opens: zoomed, its items can be off the screen. */
    fun unzoom() { if (view != ZoomView()) reset?.invoke() }

    /** From the compositor Activity's touch listener: true when taken. */
    fun onTouch(v: View, activityId: String, e: MotionEvent): Boolean {
        if (!on) return false
        if (target !== v) {
            target = v
            fun push(next: ZoomView) { view = next; NativeBridge.nativeSetView(activityId, view.zoom, view.x, view.y) }
            reset = { push(ZoomView()) }
            val scale = ScaleGestureDetector(v.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    push(view.scaled(d.scaleFactor, d.focusX, d.focusY, v.width, v.height)); return true
                }
            })
            val drag = GestureDetector(v.context, object : GestureDetector.SimpleOnGestureListener() {
                override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                    if (!scale.isInProgress) push(view.moved(-dx, -dy, v.width, v.height))
                    return true
                }
                override fun onDoubleTap(e: MotionEvent): Boolean { push(ZoomView()); return true }
            })
            detectors = scale to drag
        }
        detectors?.let { (s, g) -> s.onTouchEvent(e); g.onTouchEvent(e) }
        return true
    }
}

/** [zoom] times, the windows' origin at ([x], [y]) view pixels; kept covering the view. */
internal data class ZoomView(val zoom: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    /** Pinched by [factor] around ([fx], [fy]), which stays put. */
    fun scaled(factor: Float, fx: Float, fy: Float, w: Int, h: Int): ZoomView {
        val z = (zoom * factor).coerceIn(1f, MAX)
        val k = z / zoom
        return ZoomView(z, fx - (fx - x) * k, fy - (fy - y) * k).kept(w, h)
    }

    fun moved(dx: Float, dy: Float, w: Int, h: Int) = copy(x = x + dx, y = y + dy).kept(w, h)

    private fun kept(w: Int, h: Int) = copy(x = x.coerceIn(w * (1 - zoom), 0f), y = y.coerceIn(h * (1 - zoom), 0f))

    private companion object {
        const val MAX = 5f
    }
}

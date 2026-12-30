package me.phie.tawc.saya

/**
 * The phone's screen as a touchpad, in remote-control mode
 * ([SayaCastScreen]): one finger moves the pointer, a tap clicks, a
 * two-finger tap right-clicks, two fingers scroll. Fed the touches'
 * MotionEvent actions; Android-free so it can be unit tested.
 * shortcut: no drag (tap-and-a-half to hold the button); add it when
 * someone needs to select text or move a window on the TV.
 */
internal class SayaTouchpad(
    /** Slop and scroll units are in pixels of this density. */
    private val density: Float,
    private val out: Out,
) {
    interface Out {
        fun move(dx: Float, dy: Float)
        /** Press and release of [button], a MotionEvent.BUTTON_* bit. */
        fun click(button: Int)
        /** In wheel detents, positive away from the user, like AXIS_VSCROLL. */
        fun scroll(v: Float, h: Float)
        fun scrollEnd()
    }

    private val down = HashMap<Int, Pair<Float, Float>>()
    private var lastX = 0f
    private var lastY = 0f
    private var downTime = 0L
    /** Most fingers down at once in this gesture. */
    private var fingers = 0
    /** The gesture moved past the slop: it is no tap. */
    private var moved = false
    private var scrolling = false

    fun down(id: Int, x: Float, y: Float, time: Long) {
        if (down.isEmpty()) { downTime = time; fingers = 0; moved = false }
        down[id] = x to y
        fingers = maxOf(fingers, down.size)
        centroid().let { (cx, cy) -> lastX = cx; lastY = cy }
    }

    /** All fingers' positions of one ACTION_MOVE. */
    fun move(points: Map<Int, Pair<Float, Float>>) {
        points.forEach { (id, p) -> if (id in down) down[id] = p }
        val (cx, cy) = centroid()
        val dx = cx - lastX
        val dy = cy - lastY
        if (!moved && (dx * dx + dy * dy) < SLOP_DP * SLOP_DP * density * density) return
        moved = true
        lastX = cx; lastY = cy
        if (down.size >= 2) {
            scrolling = true
            // Natural, as on the phone: content follows the fingers.
            out.scroll(dy / (DP_PER_DETENT * density), -dx / (DP_PER_DETENT * density))
        } else if (!scrolling) {
            out.move(dx, dy)
        }
    }

    fun up(id: Int, time: Long) {
        down.remove(id) ?: return
        centroid().let { (cx, cy) -> lastX = cx; lastY = cy }
        if (down.isNotEmpty()) return
        if (scrolling) { scrolling = false; out.scrollEnd() }
        else if (!moved && time - downTime <= TAP_MS) out.click(if (fingers >= 2) BUTTON_SECONDARY else BUTTON_PRIMARY)
    }

    fun cancel() {
        down.clear()
        if (scrolling) { scrolling = false; out.scrollEnd() }
    }

    private fun centroid(): Pair<Float, Float> {
        if (down.isEmpty()) return lastX to lastY
        return down.values.sumOf { it.first.toDouble() }.toFloat() / down.size to
            down.values.sumOf { it.second.toDouble() }.toFloat() / down.size
    }

    companion object {
        const val BUTTON_PRIMARY = 1
        const val BUTTON_SECONDARY = 2
        private const val SLOP_DP = 8f
        private const val TAP_MS = 250L
        /** Finger travel per wheel detent; native makes a detent 15 logical px. */
        private const val DP_PER_DETENT = 15f
    }
}

package app.simple.felicity.decorations

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/** Never transfer a drag to a different finger. Until the first finger leaves it stays at index zero. */
internal class ControlTouch(view: View) {
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop * 0.6f
    private val xs = GestureFilter()
    private val ys = GestureFilter()
    private var pointer = -1
    private var x = 0f
    private var y = 0f
    private var dragging = false

    fun dispatch(event: MotionEvent, horizontal: Boolean, handle: (MotionEvent) -> Boolean): Boolean {
        val time = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointer = event.getPointerId(0)
                dragging = false
                x = event.x
                y = event.y
                xs.start(time, x)
                ys.start(time, y)
                return handle(event)
            }
            MotionEvent.ACTION_POINTER_DOWN -> return true
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) != pointer) return true
        }
        if (pointer == -1) return true
        if (event.actionMasked == MotionEvent.ACTION_MOVE && event.findPointerIndex(pointer) == 0) {
            if (!dragging) {
                val dx = abs(event.x - x)
                val dy = abs(event.y - y)
                if (maxOf(dx, dy) < slop) return true
                if (horizontal && dy > dx) {
                    pointer = -1
                    return send(event, MotionEvent.ACTION_CANCEL, x, y, handle)
                }
                dragging = true
            }
            x = event.x
            y = event.y
            xs.record(time, x)
            ys.record(time, y)
            return handle(event)
        }
        pointer = -1
        if (event.actionMasked != MotionEvent.ACTION_UP) {
            return send(event, MotionEvent.ACTION_CANCEL, x, y, handle)
        }
        val endX = xs.finish(time, slop)
        val endY = ys.finish(time, slop)
        if (dragging && (endX != x || endY != y)) {
            send(event, MotionEvent.ACTION_MOVE, endX, endY, handle)
        }
        return send(event, MotionEvent.ACTION_UP, endX, endY, handle)
    }

    private fun send(source: MotionEvent, action: Int, x: Float, y: Float, handle: (MotionEvent) -> Boolean): Boolean {
        val copy = MotionEvent.obtain(source.downTime, source.eventTime, action, x, y, source.metaState)
        return try { handle(copy) } finally { copy.recycle() }
    }
}

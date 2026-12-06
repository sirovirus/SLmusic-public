package com.siroloki.slmusic.ui.player

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/** Only the artwork surface owns this listener, leaving seek and EQ touches independent. */
internal class ArtworkSwipe(
    private val surface: View,
    private val image: View,
    private val canSwipe: () -> Boolean,
    private val changeTrack: (next: Boolean) -> Unit
) : View.OnTouchListener {
    private val slop = ViewConfiguration.get(surface.context).scaledTouchSlop
    private val density = surface.resources.displayMetrics.density
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var cancelled = false
    private var animating = false
    init {
        surface.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                image.animate().cancel(); image.translationX = 0f; animating = false; cancelled = true
            }
        })
    }
    private fun reset() {
        dragging = false
        surface.parent?.requestDisallowInterceptTouchEvent(false)
        image.animate().translationX(0f).setDuration(160).start()
    }
    override fun onTouch(view: View, event: MotionEvent): Boolean {
        if (animating) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!canSwipe()) return false
                image.animate().cancel()
                downX = event.x; downY = event.y; dragging = false; cancelled = false
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> { cancelled = true; reset(); return true }
            MotionEvent.ACTION_MOVE -> {
                if (cancelled) return true
                val dx = event.x - downX; val dy = event.y - downY
                if (!dragging && abs(dy) > slop && abs(dy) > abs(dx)) { cancelled = true; reset(); return true }
                if (abs(dx) > slop && abs(dx) > abs(dy) * 1.3f) {
                    dragging = true
                    surface.parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging) image.translationX = dx.coerceIn(-surface.width.toFloat(), surface.width.toFloat())
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - downX; val dy = event.y - downY
                val threshold = maxOf(64f * density, minOf(surface.width * .18f, 120f * density))
                if (!cancelled && canSwipe() && abs(dx) >= threshold && abs(dx) > abs(dy) * 1.3f) {
                    val direction = if (dx < 0) -1 else 1
                    animating = true
                    surface.parent?.requestDisallowInterceptTouchEvent(false)
                    image.animate().translationX(direction * surface.width.toFloat()).setDuration(140).withEndAction {
                        changeTrack(direction < 0)
                        image.translationX = -direction * surface.width.toFloat()
                        image.animate().translationX(0f).setDuration(180).withEndAction { animating = false }.start()
                    }.start()
                } else { if (!cancelled && !dragging) view.performClick(); reset() }
                return true
            }
            MotionEvent.ACTION_CANCEL -> { cancelled = true; reset(); return true }
        }
        return true
    }
}

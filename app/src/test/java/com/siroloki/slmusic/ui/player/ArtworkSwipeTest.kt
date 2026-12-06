package com.siroloki.slmusic.ui.player

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import android.widget.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class ArtworkSwipeTest {
    private fun scenario(gesture: (View, MutableList<Boolean>) -> Unit) {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val surface = FrameLayout(activity)
            val image = ImageView(activity)
            surface.addView(image, FrameLayout.LayoutParams(-1, -1))
            root.addView(surface, LinearLayout.LayoutParams(600, 400))
            val seek = SeekBar(activity); root.addView(seek, LinearLayout.LayoutParams(600, 80))
            val chips = HorizontalScrollView(activity); root.addView(chips, LinearLayout.LayoutParams(600, 80))
            activity.setContentView(root)
            root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(560, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 600, 560)
            val changes = mutableListOf<Boolean>()
            surface.setOnTouchListener(ArtworkSwipe(surface, image, { true }, changes::add))
            gesture(root, changes)
        } finally { controller.pause().stop().destroy() }
    }
    private fun event(view: View, action: Int, x: Float, y: Float) {
        MotionEvent.obtain(0, 100, action, x, y, 0).also { view.dispatchTouchEvent(it); it.recycle() }
    }
    private fun drag(root: View, x: Float, y: Float, endX: Float, endY: Float, cancel: Boolean = false) {
        event(root, MotionEvent.ACTION_DOWN, x, y)
        event(root, MotionEvent.ACTION_MOVE, endX, endY)
        event(root, if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, endX, endY)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }
    @Test fun leftAdvancesRightGoesBackAndAnimationReturnsImageToCenter() = scenario { root, changes ->
        drag(root, 420f, 150f, 100f, 150f)
        drag(root, 100f, 150f, 420f, 150f)
        assertEquals(listOf(true, false), changes)
        val image = ((root as LinearLayout).getChildAt(0) as FrameLayout).getChildAt(0)
        assertEquals(0f, image.translationX, .01f)
    }
    @Test fun shortVerticalDiagonalCancelledAndMultitouchDragsDoNotChangeTrack() = scenario { root, changes ->
        drag(root, 250f, 100f, 275f, 100f)
        drag(root, 250f, 100f, 260f, 350f)
        drag(root, 250f, 100f, 450f, 350f)
        drag(root, 100f, 100f, 450f, 100f, cancel = true)
        event(root, MotionEvent.ACTION_DOWN, 100f, 100f)
        event(root, MotionEvent.ACTION_POINTER_DOWN, 150f, 100f)
        event(root, MotionEvent.ACTION_UP, 450f, 100f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(changes.isEmpty())
    }
    @Test fun seekAndEqRowsCannotTriggerArtworkSwipe() = scenario { root, changes ->
        drag(root, 420f, 430f, 100f, 430f)
        drag(root, 420f, 520f, 100f, 520f)
        assertTrue(changes.isEmpty())
    }
}

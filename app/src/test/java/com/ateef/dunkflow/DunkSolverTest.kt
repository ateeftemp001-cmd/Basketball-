package com.ateef.dunkflow

import android.content.Context
import android.graphics.Color
import android.graphics.PointF
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.hypot

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DunkSolverTest {

    @Test
    fun `app name matches DunkFlowBot`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("DunkFlowBot", context.getString(R.string.app_name))
    }

    @Test
    fun `sequential basket coverage targets closest hoop below ball`() {
        val w = 720
        val h = 1280
        val pixels = IntArray(w * h) { Color.rgb(240, 245, 255) }

        drawCircle(pixels, w, h, 360f, 300f, 28f, Color.rgb(245, 120, 20)) // Ball
        drawRect(pixels, w, h, 320, 620, 440, 650, Color.rgb(245, 110, 20)) // Next hoop
        drawRect(pixels, w, h, 300, 960, 420, 990, Color.rgb(245, 110, 20)) // Lower hoop

        val solver = DunkSolver()
        val result = solver.detectFromPixels(pixels, w, h, 108f, null, 1000L)

        assertNotNull(result.ball)
        assertNotNull(result.targetHoop)
        val ball = result.ball!!
        val hoop = result.targetHoop!!
        assertEquals(2, result.allHoopsBelow.size)
        assertTrue(hoop.y < 700f)
        assertEquals(2, result.rampPoints.size)
        assertEquals(ball.y + 34f, result.rampPoints.first().y, 1f)
        assertEquals(hoop.y - 24f, result.rampPoints.last().y, 1f)
    }

    @Test
    fun `bomb avoidance routes 3-point quadTo outside bombMargin`() {
        val w = 720
        val h = 1280
        val pixels = IntArray(w * h) { Color.rgb(240, 245, 255) }

        drawCircle(pixels, w, h, 360f, 300f, 28f, Color.rgb(245, 120, 20)) // Ball
        drawRect(pixels, w, h, 310, 820, 410, 850, Color.rgb(245, 110, 20)) // Hoop
        drawCircle(pixels, w, h, 360f, 560f, 32f, Color.rgb(42, 48, 54))   // Charcoal bomb on direct path

        val margin = 108f
        val solver = DunkSolver()
        val result = solver.detectFromPixels(pixels, w, h, margin, null, 1000L)

        assertEquals(1, result.bombs.size)
        assertEquals(3, result.rampPoints.size)

        val p0 = result.rampPoints[0]
        val p1 = result.rampPoints[1]
        val p2 = result.rampPoints[2]
        val bomb = result.bombs.first()

        for (i in 0..20) {
            val t = i / 20f
            val inv = 1f - t
            val x = inv * inv * p0.x + 2f * inv * t * p1.x + t * t * p2.x
            val y = inv * inv * p0.y + 2f * inv * t * p1.y + t * t * p2.y
            val dist = hypot(x - bomb.x, y - bomb.y)
            assertTrue("Curve point too close to bomb: $dist", dist >= margin - 2f)
        }
    }

    @Test
    fun `moving hoop tracker predicts horizontal lead`() {
        val solver = DunkSolver()
        val w = 1080
        val h = 1920

        val frame1 = IntArray(w * h) { Color.rgb(240, 245, 255) }
        drawCircle(frame1, w, h, 500f, 400f, 30f, Color.rgb(245, 120, 20))
        drawRect(frame1, w, h, 440, 900, 560, 932, Color.rgb(245, 110, 20))

        val frame2 = IntArray(w * h) { Color.rgb(240, 245, 255) }
        drawCircle(frame2, w, h, 500f, 400f, 30f, Color.rgb(245, 120, 20))
        drawRect(frame2, w, h, 480, 900, 600, 932, Color.rgb(245, 110, 20)) // +40px in 0.2s -> vx = +200 px/s

        solver.detectFromPixels(frame1, w, h, 108f, null, 1000L)
        val result2 = solver.detectFromPixels(frame2, w, h, 108f, null, 1200L)

        assertNotNull(result2.predictedHoop)
        assertTrue(result2.hoopVx > 150f)
        assertTrue(result2.predictedHoop!!.x > result2.targetHoop!!.x + 50f)
    }

    @Test
    fun `bonus star routing curves through safe yellow star`() {
        val solver = DunkSolver()
        val ball = DetectedCircle(360f, 300f, 28f, 56f, 56f)
        val target = PointF(360f, 820f)
        val star = DetectedCircle(450f, 560f, 20f, 40f, 40f)

        val (points, routedStar) = solver.planRamp(
            ball = ball,
            predictedTarget = target,
            bombs = emptyList(),
            stars = listOf(star),
            bombMarginPx = 108f,
            screenWidth = 720f
        )

        assertEquals(star, routedStar)
        assertEquals(3, points.size)
        val midX = 0.25f * points[0].x + 0.5f * points[1].x + 0.25f * points[2].x
        assertEquals(star.x, midX, 2f)
    }

    private fun drawCircle(
        pixels: IntArray,
        w: Int,
        h: Int,
        cx: Float,
        cy: Float,
        r: Float,
        color: Int
    ) {
        val minX = (cx - r).toInt().coerceAtLeast(0)
        val maxX = (cx + r).toInt().coerceAtMost(w - 1)
        val minY = (cy - r).toInt().coerceAtLeast(0)
        val maxY = (cy + r).toInt().coerceAtMost(h - 1)
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                if (hypot(x - cx, y - cy) <= r) {
                    pixels[y * w + x] = color
                }
            }
        }
    }

    private fun drawRect(
        pixels: IntArray,
        w: Int,
        h: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        color: Int
    ) {
        for (y in top.coerceAtLeast(0)..bottom.coerceAtMost(h - 1)) {
            for (x in left.coerceAtLeast(0)..right.coerceAtMost(w - 1)) {
                pixels[y * w + x] = color
            }
        }
    }
}

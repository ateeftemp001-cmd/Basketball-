package com.ateef.dunkflow

import android.graphics.Bitmap
import android.graphics.PointF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

object DunkSolver {

    data class SolveResult(
        val ball: PointF?,
        val hoops: List<PointF>,
        val bombs: List<PointF>,
        val route: List<PointF>
    )

    private class Cluster(
        var sumX: Float,
        var sumY: Float,
        var count: Int,
        var minX: Float,
        var maxX: Float,
        var minY: Float,
        var maxY: Float
    ) {
        val cx: Float get() = sumX / count
        val cy: Float get() = sumY / count
    }

    fun analyze(bmp: Bitmap, bombMargin: Float): SolveResult {
        val w = bmp.width
        val h = bmp.height
        val minY = (h * 0.13f).toInt()
        val maxY = (h * 0.87f).toInt()
        val bandH = maxY - minY
        if (bandH <= 20 || w <= 40) return SolveResult(null, emptyList(), emptyList(), emptyList())

        val pixels = IntArray(w * bandH)
        bmp.getPixels(pixels, 0, w, 0, minY, w, bandH)

        val step = 5
        val warmPts = ArrayList<PointF>(512)
        val greenPts = ArrayList<PointF>(256)
        val darkPts = ArrayList<PointF>(256)

        val scoreHudMaxX = (w * 0.30f).toInt()
        val scoreHudMaxY = (h * 0.23f).toInt()

        var row = 0
        while (row < bandH) {
            val rowOffset = row * w
            val screenY = minY + row
            var x = 20
            while (x < w - 20) {
                // Skip top-left score digits (0 / 150 POINTS) so they never trigger false bombs
                if (x < scoreHudMaxX && screenY < scoreHudMaxY) {
                    x += step
                    continue
                }

                val p = pixels[rowOffset + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF

                // Ignore our own cyan HUD route (#00E5FF)
                if (r < 30 && g > 200 && b > 220) {
                    x += step
                    continue
                }

                // Pure orange ball & hoop rim (r - g > 55 excludes yellow stars)
                if (r > 175 && g in 45..165 && b < 105 && (r - g) > 55 && (r - b) > 95) {
                    warmPts.add(PointF(x.toFloat(), screenY.toFloat()))
                } else if (g > 165 && r < 145 && b in 85..185 && (g - r) > 35) {
                    // Scored green hoop
                    greenPts.add(PointF(x.toFloat(), screenY.toFloat()))
                } else if (r < 75 && g < 82 && b < 88) {
                    // Dark charcoal bomb body
                    darkPts.add(PointF(x.toFloat(), screenY.toFloat()))
                }
                x += step
            }
            row += step
        }

        // Wide horizontal merge (distX = 115f) keeps left & right sides of a hoop rim as ONE center
        val warmClusters = clusterPoints(warmPts, distX = 115f, distY = 26f, minCount = 3)
        var ball: PointF? = null
        val allHoops = ArrayList<PointF>()

        for (c in warmClusters) {
            val spanX = c.maxX - c.minX
            val spanY = c.maxY - c.minY
            if (spanX in 22f..82f && spanY in 20f..82f) {
                if (ball == null || c.cy < ball.y) {
                    ball = PointF(c.cx, c.cy)
                }
            } else if (spanX in 95f..320f && spanY in 8f..72f) {
                allHoops.add(PointF(c.cx, c.cy))
            }
        }

        if (ball == null && greenPts.isNotEmpty()) {
            val gClusters = clusterPoints(greenPts, distX = 115f, distY = 28f, minCount = 3)
            val topGreen = gClusters.minByOrNull { it.cy }
            if (topGreen != null && (topGreen.maxX - topGreen.minX) in 95f..320f) {
                ball = PointF(topGreen.cx, topGreen.maxY + 14f)
            }
        }

        // Target ONLY the single immediate next hoop below the ball (saves ink & prevents EMPTY)
        val nextHoop = if (ball != null) {
            allHoops.filter { it.y > ball.y + 55f }.minByOrNull { it.y }
        } else {
            allHoops.minByOrNull { it.y }
        }

        val bombClusters = clusterPoints(darkPts, distX = 55f, distY = 45f, minCount = 5)
        val bombs = bombClusters.filter {
            val sx = it.maxX - it.minX
            val sy = it.maxY - it.minY
            sx in 26f..110f && sy in 26f..110f
        }.map { PointF(it.cx, it.cy) }

        val targetList = listOfNotNull(nextHoop)
        val route = buildSingleHoopRoute(ball, nextHoop, bombs, w.toFloat(), bombMargin)
        return SolveResult(ball, targetList, bombs, route)
    }

    private fun clusterPoints(pts: List<PointF>, distX: Float, distY: Float, minCount: Int): List<Cluster> {
        val out = ArrayList<Cluster>()
        for (p in pts) {
            var matched: Cluster? = null
            for (c in out) {
                if (abs(p.x - c.cx) <= distX && abs(p.y - c.cy) <= distY) {
                    matched = c
                    break
                }
            }
            if (matched != null) {
                matched.sumX += p.x
                matched.sumY += p.y
                matched.count++
                matched.minX = min(matched.minX, p.x)
                matched.maxX = max(matched.maxX, p.x)
                matched.minY = min(matched.minY, p.y)
                matched.maxY = max(matched.maxY, p.y)
            } else {
                out.add(Cluster(p.x, p.y, 1, p.x, p.x, p.y, p.y))
            }
        }
        return out.filter { it.count >= minCount }
    }

    private fun buildSingleHoopRoute(
        ball: PointF?,
        hoop: PointF?,
        bombs: List<PointF>,
        screenW: Float,
        bombMargin: Float
    ): List<PointF> {
        if (ball == null || hoop == null) return emptyList()

        val start = PointF(ball.x, ball.y + 32f)
        val end = PointF(hoop.x, hoop.y - 22f)

        val blocker = bombs.firstOrNull { b ->
            b.y in (start.y - 25f)..(end.y + 35f) &&
                pointToSegmentDist(b.x, b.y, start.x, start.y, end.x, end.y) < bombMargin
        }

        if (blocker != null) {
            val leftX = (blocker.x - bombMargin - 16f).coerceAtLeast(55f)
            val rightX = (blocker.x + bombMargin + 16f).coerceAtMost(screenW - 55f)
            val safeX = if (abs(rightX - blocker.x) >= abs(blocker.x - leftX)) rightX else leftX
            val midY = ((start.y + end.y) * 0.5f).coerceIn(start.y + 20f, end.y - 20f)
            return listOf(start, PointF(safeX, midY), end)
        }

        return listOf(start, end)
    }

    private fun pointToSegmentDist(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1f) return hypot(px - x1, py - y1)
        val t = (((px - x1) * dx + (py - y1) * dy) / lenSq).coerceIn(0f, 1f)
        return hypot(px - (x1 + t * dx), py - (y1 + t * dy))
    }
}

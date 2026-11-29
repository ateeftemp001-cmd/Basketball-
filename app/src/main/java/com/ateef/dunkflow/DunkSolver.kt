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
        val minY = (h * 0.12f).toInt()
        val maxY = (h * 0.88f).toInt()
        val bandH = maxY - minY
        if (bandH <= 20 || w <= 40) return SolveResult(null, emptyList(), emptyList(), emptyList())

        val pixels = IntArray(w * bandH)
        bmp.getPixels(pixels, 0, w, 0, minY, w, bandH)

        val step = 5
        val warmPts = ArrayList<PointF>(512)
        val greenPts = ArrayList<PointF>(256)
        val darkPts = ArrayList<PointF>(256)

        var row = 0
        while (row < bandH) {
            val rowOffset = row * w
            val screenY = (minY + row).toFloat()
            var x = 20
            while (x < w - 20) {
                val p = pixels[rowOffset + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF

                // Ignore our own cyan HUD route (#00E5FF)
                if (r < 30 && g > 200 && b > 220) {
                    x += step
                    continue
                }

                // Orange / red-orange basketball & active hoop rims
                if (r > 165 && g in 40..175 && b < 110 && (r - g) > 35 && (r - b) > 85) {
                    warmPts.add(PointF(x.toFloat(), screenY))
                } else if (g > 165 && r < 145 && b in 85..185 && (g - r) > 35) {
                    // Scored green hoop
                    greenPts.add(PointF(x.toFloat(), screenY))
                } else if (r < 78 && g < 85 && b < 92) {
                    // Dark charcoal bomb body
                    darkPts.add(PointF(x.toFloat(), screenY))
                }
                x += step
            }
            row += step
        }

        val warmClusters = clusterPoints(warmPts, distX = 68f, distY = 34f, minCount = 3)
        var ball: PointF? = null
        val hoops = ArrayList<PointF>()

        for (c in warmClusters) {
            val spanX = c.maxX - c.minX
            val spanY = c.maxY - c.minY
            if (spanX in 20f..85f && spanY in 18f..85f) {
                if (ball == null || c.cy < ball.y) {
                    ball = PointF(c.cx, c.cy)
                }
            } else if (spanX in 95f..310f && spanY in 8f..75f) {
                hoops.add(PointF(c.cx, c.cy))
            }
        }

        if (ball == null && greenPts.isNotEmpty()) {
            val gClusters = clusterPoints(greenPts, distX = 75f, distY = 36f, minCount = 3)
            val topGreen = gClusters.minByOrNull { it.cy }
            if (topGreen != null && (topGreen.maxX - topGreen.minX) in 95f..310f) {
                ball = PointF(topGreen.cx, topGreen.maxY + 14f)
            }
        }

        val targetHoops = if (ball != null) {
            hoops.filter { it.y > ball.y + 45f }.sortedBy { it.y }
        } else {
            hoops.sortedBy { it.y }
        }

        val bombClusters = clusterPoints(darkPts, distX = 55f, distY = 45f, minCount = 4)
        val bombs = bombClusters.filter {
            val sx = it.maxX - it.minX
            val sy = it.maxY - it.minY
            sx in 24f..115f && sy in 24f..115f
        }.map { PointF(it.cx, it.cy) }

        val route = buildRoute(ball, targetHoops, bombs, w.toFloat(), bombMargin)
        return SolveResult(ball, targetHoops, bombs, route)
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

    private fun buildRoute(
        ball: PointF?,
        hoops: List<PointF>,
        bombs: List<PointF>,
        screenW: Float,
        bombMargin: Float
    ): List<PointF> {
        if (ball == null || hoops.isEmpty()) return emptyList()

        val waypoints = ArrayList<PointF>()
        var curr = PointF(ball.x, ball.y + 32f)
        waypoints.add(curr)

        for (i in hoops.indices) {
            val h = hoops[i]
            val target = PointF(h.x, if (i == hoops.lastIndex) h.y - 22f else h.y + 10f)

            val blocker = bombs.firstOrNull { b ->
                b.y in (curr.y - 25f)..(target.y + 35f) &&
                    pointToSegmentDist(b.x, b.y, curr.x, curr.y, target.x, target.y) < bombMargin
            }

            if (blocker != null) {
                val leftX = (blocker.x - bombMargin - 16f).coerceAtLeast(55f)
                val rightX = (blocker.x + bombMargin + 16f).coerceAtMost(screenW - 55f)
                val safeX = if (abs(rightX - blocker.x) >= abs(blocker.x - leftX)) rightX else leftX
                val midY = ((curr.y + target.y) * 0.5f).coerceIn(curr.y + 20f, target.y - 20f)
                waypoints.add(PointF(safeX, midY))
            }

            waypoints.add(target)
            curr = target
        }
        return waypoints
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

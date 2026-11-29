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
        val hoop: PointF?,
        val bombs: List<PointF>,
        val route: List<PointF>,
        val hoopTrackMinX: Float,
        val hoopTrackMaxX: Float,
        val isMovingHoop: Boolean,
        val isGameplay: Boolean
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

    private var reusablePixels: IntArray = IntArray(0)
    private var trackedHoopY = -1f
    private var minSeenHoopX = 9999f
    private var maxSeenHoopX = -1f

    fun resetTrack() {
        trackedHoopY = -1f
        minSeenHoopX = 9999f
        maxSeenHoopX = -1f
    }

    @Synchronized
    fun analyze(bmp: Bitmap, bombMargin: Float, dropOffset: Float = 85f): SolveResult {
        val w = bmp.width
        val h = bmp.height
        val minY = (h * 0.16f).toInt()
        val maxY = (h * 0.87f).toInt()
        val bandH = maxY - minY
        if (bandH <= 20 || w <= 40) {
            return SolveResult(null, null, emptyList(), emptyList(), 0f, 0f, false, false)
        }

        val needed = w * bandH
        if (reusablePixels.size < needed) {
            reusablePixels = IntArray(needed)
        }
        val pixels = reusablePixels
        bmp.getPixels(pixels, 0, w, 0, minY, w, bandH)

        // Verify bright Dunk Flow board background
        var bgSamples = 0
        var brightSamples = 0
        var sy = 20
        while (sy < bandH - 20) {
            val rowOff = sy * w
            var sx = (w * 0.25f).toInt()
            val endX = (w * 0.75f).toInt()
            while (sx < endX) {
                val p = pixels[rowOff + sx]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                bgSamples++
                if (r > 218 && g > 218 && b > 212) brightSamples++
                sx += 60
            }
            sy += 60
        }
        val isGameplay = bgSamples > 0 && (brightSamples.toFloat() / bgSamples) > 0.62f
        if (!isGameplay) {
            resetTrack()
            return SolveResult(null, null, emptyList(), emptyList(), 0f, 0f, false, false)
        }

        val step = 8
        val warmPts = ArrayList<PointF>(384)
        val greenPts = ArrayList<PointF>(192)
        val darkPts = ArrayList<PointF>(192)

        val scoreHudMaxX = (w * 0.34f).toInt()
        val scoreHudMaxY = (h * 0.24f).toInt()

        var row = 0
        while (row < bandH) {
            val rowOffset = row * w
            val screenY = minY + row
            var x = 24
            while (x < w - 24) {
                if (x < scoreHudMaxX && screenY < scoreHudMaxY) {
                    x += step
                    continue
                }

                val p = pixels[rowOffset + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF

                // Ignore our own cyan HUD guide (#00E5FF)
                if (r < 30 && g > 200 && b > 220) {
                    x += step
                    continue
                }

                if (r > 175 && g in 45..165 && b < 105 && (r - g) > 55 && (r - b) > 95) {
                    warmPts.add(PointF(x.toFloat(), screenY.toFloat()))
                } else if (g > 165 && r < 145 && b in 85..185 && (g - r) > 35) {
                    greenPts.add(PointF(x.toFloat(), screenY.toFloat()))
                } else if (r < 72 && g < 78 && b < 84) {
                    darkPts.add(PointF(x.toFloat(), screenY.toFloat()))
                }
                x += step
            }
            row += step
        }

        val warmClusters = clusterPoints(warmPts, distX = 115f, distY = 28f, minCount = 2)
        var ball: PointF? = null
        val allHoops = ArrayList<PointF>()

        for (c in warmClusters) {
            val spanX = c.maxX - c.minX
            val spanY = c.maxY - c.minY
            if (spanX in 18f..85f && spanY in 16f..85f) {
                if (ball == null || c.cy < ball.y) {
                    ball = PointF(c.cx, c.cy)
                }
            } else if (spanX in 90f..325f && spanY in 6f..75f) {
                allHoops.add(PointF(c.cx, c.cy))
            }
        }

        if (ball == null && greenPts.isNotEmpty()) {
            val gClusters = clusterPoints(greenPts, distX = 115f, distY = 28f, minCount = 2)
            val topGreen = gClusters.minByOrNull { it.cy }
            if (topGreen != null && (topGreen.maxX - topGreen.minX) in 90f..325f) {
                ball = PointF(topGreen.cx, topGreen.maxY + 14f)
            }
        }

        val nextHoop = if (ball != null) {
            allHoops.filter { it.y > ball.y + 65f }.minByOrNull { it.y }
        } else {
            allHoops.minByOrNull { it.y }
        }

        // Record moving hoop horizontal range so user sees its swing path
        var moving = false
        if (nextHoop != null) {
            if (abs(nextHoop.y - trackedHoopY) > 55f) {
                trackedHoopY = nextHoop.y
                minSeenHoopX = nextHoop.x
                maxSeenHoopX = nextHoop.x
            } else {
                minSeenHoopX = min(minSeenHoopX, nextHoop.x)
                maxSeenHoopX = max(maxSeenHoopX, nextHoop.x)
            }
            moving = (maxSeenHoopX - minSeenHoopX) > 35f
        } else {
            resetTrack()
        }

        val bombClusters = clusterPoints(darkPts, distX = 50f, distY = 45f, minCount = 4)
        val bombs = bombClusters.filter {
            val sx = it.maxX - it.minX
            val sy = it.maxY - it.minY
            val ratio = if (sy > 1f) sx / sy else 99f
            sx in 26f..110f && sy in 26f..110f && ratio in 0.65f..1.45f
        }.map { PointF(it.cx, it.cy) }

        val route = buildGuideRoute(ball, nextHoop, bombs, w.toFloat(), bombMargin, dropOffset)
        return SolveResult(ball, nextHoop, bombs, route, minSeenHoopX, maxSeenHoopX, moving, true)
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

    private fun buildGuideRoute(
        ball: PointF?,
        hoop: PointF?,
        bombs: List<PointF>,
        screenW: Float,
        bombMargin: Float,
        dropOffset: Float
    ): List<PointF> {
        if (ball == null || hoop == null) return emptyList()

        val catchBackX = when {
            hoop.x > ball.x + 18f -> -12f
            hoop.x < ball.x - 18f -> 12f
            else -> 0f
        }
        val startX = (ball.x + catchBackX).coerceIn(45f, screenW - 45f)
        val startY = (ball.y + dropOffset).coerceAtMost(hoop.y - 42f)

        val start = PointF(startX, startY)
        val end = PointF(hoop.x, hoop.y - 24f)

        val pts = ArrayList<PointF>(4)
        pts.add(start)

        val blocker = bombs.firstOrNull { b ->
            b.y in (start.y - 25f)..(end.y + 35f) &&
                pointToSegmentDist(b.x, b.y, start.x, start.y, end.x, end.y) < bombMargin
        }

        if (blocker != null) {
            val leftX = (blocker.x - bombMargin - 16f).coerceAtLeast(55f)
            val rightX = (blocker.x + bombMargin + 16f).coerceAtMost(screenW - 55f)
            val safeX = if (abs(rightX - blocker.x) >= abs(blocker.x - leftX)) rightX else leftX
            val midY = ((start.y + end.y) * 0.5f).coerceIn(start.y + 20f, end.y - 20f)
            pts.add(PointF(safeX, midY))
        } else if (abs(end.x - start.x) > 55f && abs(end.y - start.y) > 120f) {
            val brakeX = start.x + (end.x - start.x) * 0.72f
            val brakeY = start.y + (end.y - start.y) * 0.84f
            pts.add(PointF(brakeX, brakeY))
        }

        pts.add(end)
        return pts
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

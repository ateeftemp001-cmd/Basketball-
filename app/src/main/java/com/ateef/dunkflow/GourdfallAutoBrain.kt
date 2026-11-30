package com.ateef.dunkflow

import android.graphics.Bitmap
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

object GourdfallAutoBrain {

    data class Decision(
        val steerX: Float,
        val steerY: Float,
        val isDodging: Boolean,
        val isModalPopup: Boolean,
        val targetFound: Boolean
    )

    private var reusablePixels: IntArray = IntArray(0)
    private var patrolAngle = 0f

    @Synchronized
    fun analyze(bmp: Bitmap, curX: Float, curY: Float): Decision {
        val w = bmp.width
        val h = bmp.height
        val minY = (h * 0.17f).toInt()
        val maxY = (h * 0.77f).toInt()
        val bandH = maxY - minY
        if (bandH <= 20 || w <= 40) {
            return Decision(0f, 0f, isDodging = false, isModalPopup = false, targetFound = false)
        }

        val needed = w * bandH
        if (reusablePixels.size < needed) {
            reusablePixels = IntArray(needed)
        }
        val pixels = reusablePixels
        bmp.getPixels(pixels, 0, w, 0, minY, w, bandH)

        val step = 10
        val leftX = (w * 0.06f).toInt()
        val rightX = (w * 0.94f).toInt()

        var totalSamples = 0
        var darkModalSamples = 0

        var redCount = 0
        var redSumX = 0f
        var redSumY = 0f
        var nearRedCount = 0
        var nearRedSumX = 0f
        var nearRedSumY = 0f

        val targetXs = FloatArray(160)
        val targetYs = FloatArray(160)
        var targetCount = 0

        var row = 0
        while (row < bandH) {
            val rowOff = row * w
            val sy = (minY + row).toFloat()
            var x = leftX
            while (x < rightX) {
                val p = pixels[rowOff + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val sx = x.toFloat()

                totalSamples++
                if (r < 68 && g < 68 && b < 78) {
                    darkModalSamples++
                }

                // Red chili dash telegraph lanes & hazard projectiles
                if (r > 180 && g < 85 && b < 85 && (r - g) > 105) {
                    redCount++
                    redSumX += sx
                    redSumY += sy
                    if (hypot(sx - curX, sy - curY) < 280f) {
                        nearRedCount++
                        nearRedSumX += sx
                        nearRedSumY += sy
                    }
                } else if (targetCount < 160) {
                    // Pumpkins (orange), watermelons/gourds (green), golden gourds (yellow)
                    val isOrangeGourd = r > 185 && g in 75..165 && b < 85 && (r - b) > 110
                    val isGreenGourd = g > 155 && r < 135 && b < 120 && (g - r) > 35
                    val isGoldGourd = r > 195 && g > 170 && b < 95
                    if (isOrangeGourd || isGreenGourd || isGoldGourd) {
                        targetXs[targetCount] = sx
                        targetYs[targetCount] = sy
                        targetCount++
                    }
                }
                x += step
            }
            row += step
        }

        // Lantern upgrade card overlay or Replay screen dims the arena darkly
        val isModalPopup = totalSamples > 0 && (darkModalSamples.toFloat() / totalSamples) > 0.48f
        if (isModalPopup) {
            return Decision(0f, 0f, isDodging = false, isModalPopup = true, targetFound = false)
        }

        // Priority 1: Perpendicular dodge away from nearby red chili/mushroom telegraph lines
        if (nearRedCount >= 3) {
            val rx = nearRedSumX / nearRedCount
            val ry = nearRedSumY / nearRedCount
            var awayX = curX - rx
            var awayY = curY - ry
            val dist = hypot(awayX, awayY).coerceAtLeast(1f)
            awayX /= dist
            awayY /= dist

            // Add 90-degree sidestep toward arena center so farmer exits the red line fast
            val centerX = w * 0.50f
            val centerY = h * 0.48f
            val perp1X = -awayY
            val perp1Y = awayX
            val perp2X = awayY
            val perp2Y = -awayX
            val dot1 = perp1X * (centerX - curX) + perp1Y * (centerY - curY)
            val sideX = if (dot1 >= 0f) perp1X else perp2X
            val sideY = if (dot1 >= 0f) perp1Y else perp2Y

            var dodgeX = awayX * 0.55f + sideX * 0.85f
            var dodgeY = awayY * 0.55f + sideY * 0.85f
            val mag = hypot(dodgeX, dodgeY).coerceAtLeast(0.01f)
            dodgeX = (dodgeX / mag).coerceIn(-1f, 1f)
            dodgeY = (dodgeY / mag).coerceIn(-1f, 1f)
            return Decision(dodgeX, dodgeY, isDodging = true, isModalPopup = false, targetFound = targetCount > 0)
        }

        // Priority 2: Steer toward the safest nearby gourd cluster
        if (targetCount > 0) {
            val globalRedX = if (redCount > 0) redSumX / redCount else -9999f
            val globalRedY = if (redCount > 0) redSumY / redCount else -9999f

            var bestIdx = -1
            var bestScore = -1e9f
            for (i in 0 until targetCount) {
                val tx = targetXs[i]
                val ty = targetYs[i]
                val distToFarmer = hypot(tx - curX, ty - curY)
                val distToRed = if (redCount > 0) hypot(tx - globalRedX, ty - globalRedY) else 999f
                val hazardPenalty = if (distToRed < 210f) (210f - distToRed) * 4.5f else 0f
                val score = -distToFarmer - hazardPenalty
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }

            if (bestIdx >= 0) {
                val dx = targetXs[bestIdx] - curX
                val dy = targetYs[bestIdx] - curY
                val dist = hypot(dx, dy)
                if (dist > 18f) {
                    val scale = (dist / 130f).coerceIn(0.35f, 1.0f)
                    return Decision(
                        steerX = (dx / dist) * scale,
                        steerY = (dy / dist) * scale,
                        isDodging = false,
                        isModalPopup = false,
                        targetFound = true
                    )
                }
            }
        }

        // Priority 3: Smooth arena patrol sweep while slashing between spawns
        patrolAngle += 0.24f
        val patrolX = w * 0.50f + cos(patrolAngle) * (w * 0.24f)
        val patrolY = h * 0.47f + sin(patrolAngle * 0.7f) * (h * 0.13f)
        val pdx = patrolX - curX
        val pdy = patrolY - curY
        val pdist = hypot(pdx, pdy).coerceAtLeast(1f)
        return Decision(
            steerX = (pdx / pdist) * 0.55f,
            steerY = (pdy / pdist) * 0.55f,
            isDodging = false,
            isModalPopup = false,
            targetFound = false
        )
    }
}

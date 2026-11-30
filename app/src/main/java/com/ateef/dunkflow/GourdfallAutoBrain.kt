package com.ateef.dunkflow

import android.graphics.Bitmap
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

object GourdfallAutoBrain {

    data class Decision(
        val steerX: Float,
        val steerY: Float,
        val shouldSwing: Boolean,
        val isDodging: Boolean,
        val isRoundComplete: Boolean,
        val statusLabel: String
    )

    private var arenaPixels: IntArray = IntArray(0)
    private var cardPixels: IntArray = IntArray(0)
    private var lastFarmerX = -1f
    private var lastFarmerY = -1f
    private var patrolAngle = 0f

    @Synchronized
    fun analyze(bmp: Bitmap): Decision {
        val w = bmp.width
        val h = bmp.height
        val defaultX = w * 0.50f
        val defaultY = h * 0.47f
        if (w <= 40 || h <= 80) {
            return Decision(0f, 0f, shouldSwing = false, isDodging = false, isRoundComplete = false, statusLabel = "WAIT")
        }

        // 1. Detect white "Round complete" card at bottom (y: 75%..89%, x: 12%..62%)
        val cardLeft = (w * 0.12f).toInt()
        val cardRight = (w * 0.62f).toInt()
        val cardTop = (h * 0.75f).toInt()
        val cardBot = (h * 0.89f).toInt()
        val cw = cardRight - cardLeft
        val ch = cardBot - cardTop
        if (cw > 10 && ch > 10) {
            val cNeeded = cw * ch
            if (cardPixels.size < cNeeded) cardPixels = IntArray(cNeeded)
            bmp.getPixels(cardPixels, 0, cw, cardLeft, cardTop, cw, ch)
            var cSamples = 0
            var whiteSamples = 0
            var cy = 0
            while (cy < ch) {
                val off = cy * cw
                var cx = 0
                while (cx < cw) {
                    val p = cardPixels[off + cx]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    cSamples++
                    if (r > 235 && g > 235 && b > 235) whiteSamples++
                    cx += 12
                }
                cy += 12
            }
            if (cSamples > 0 && (whiteSamples.toFloat() / cSamples) > 0.36f) {
                lastFarmerX = -1f
                lastFarmerY = -1f
                return Decision(0f, 0f, shouldSwing = false, isDodging = false, isRoundComplete = true, statusLabel = "DONE")
            }
        }

        // 2. Scan green arena (y: 19%..72%)
        val minY = (h * 0.19f).toInt()
        val maxY = (h * 0.72f).toInt()
        val bandH = maxY - minY
        val needed = w * bandH
        if (arenaPixels.size < needed) arenaPixels = IntArray(needed)
        val pixels = arenaPixels
        bmp.getPixels(pixels, 0, w, 0, minY, w, bandH)

        val step = 10
        val leftX = (w * 0.06f).toInt()
        val rightX = (w * 0.94f).toInt()

        var cyanCount = 0
        var cyanSumX = 0f
        var cyanSumY = 0f

        var redCount = 0
        var redSumX = 0f
        var redSumY = 0f
        val redXs = FloatArray(140)
        val redYs = FloatArray(140)
        var redStored = 0

        val targetXs = FloatArray(180)
        val targetYs = FloatArray(180)
        val targetWeights = FloatArray(180)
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

                // Farmer's cyan ring under feet
                if (r < 85 && g > 175 && b > 195 && (b - r) > 115) {
                    cyanCount++
                    cyanSumX += sx
                    cyanSumY += sy
                } else if (r > 198 && g < 62 && b < 62 && (r - g) > 140) {
                    // Red chili dash lane / red pellet / red enemy
                    redCount++
                    redSumX += sx
                    redSumY += sy
                    if (redStored < 140) {
                        redXs[redStored] = sx
                        redYs[redStored] = sy
                        redStored++
                    }
                } else if (targetCount < 180) {
                    // Golden lantern pedestal rings & gold gourds (high priority)
                    val isGoldLanternOrGourd = r > 215 && g > 175 && b < 95 && (r - b) > 130
                    // Orange pumpkins
                    val isOrangePumpkin = r > 195 && g in 80..165 && b < 75 && (r - b) > 125
                    // Green watermelons / gourds
                    val isGreenGourd = g > 155 && r < 130 && b < 115 && (g - r) > 40

                    if (isGoldLanternOrGourd || isOrangePumpkin || isGreenGourd) {
                        targetXs[targetCount] = sx
                        targetYs[targetCount] = sy
                        targetWeights[targetCount] = if (isGoldLanternOrGourd) 110f else 0f
                        targetCount++
                    }
                }
                x += step
            }
            row += step
        }

        val farmerX: Float
        val farmerY: Float
        if (cyanCount >= 2) {
            farmerX = cyanSumX / cyanCount
            farmerY = cyanSumY / cyanCount
            lastFarmerX = farmerX
            lastFarmerY = farmerY
        } else if (lastFarmerX > 0f) {
            farmerX = lastFarmerX
            farmerY = lastFarmerY
        } else {
            farmerX = defaultX
            farmerY = defaultY
        }

        // Priority 1: Perpendicular sidestep away from red chili dash lines / pink-red projectiles
        var nearRedCount = 0
        var nearRedSumX = 0f
        var nearRedSumY = 0f
        for (i in 0 until redStored) {
            if (hypot(redXs[i] - farmerX, redYs[i] - farmerY) < 265f) {
                nearRedCount++
                nearRedSumX += redXs[i]
                nearRedSumY += redYs[i]
            }
        }

        if (nearRedCount >= 3) {
            val rx = nearRedSumX / nearRedCount
            val ry = nearRedSumY / nearRedCount
            var awayX = farmerX - rx
            var awayY = farmerY - ry
            val dist = hypot(awayX, awayY).coerceAtLeast(1f)
            awayX /= dist
            awayY /= dist

            val centerX = w * 0.50f
            val centerY = h * 0.47f
            val perp1X = -awayY
            val perp1Y = awayX
            val perp2X = awayY
            val perp2Y = -awayX
            val dot1 = perp1X * (centerX - farmerX) + perp1Y * (centerY - farmerY)
            val sideX = if (dot1 >= 0f) perp1X else perp2X
            val sideY = if (dot1 >= 0f) perp1Y else perp2Y

            var dodgeX = awayX * 0.50f + sideX * 0.87f
            var dodgeY = awayY * 0.50f + sideY * 0.87f
            val mag = hypot(dodgeX, dodgeY).coerceAtLeast(0.01f)
            dodgeX = (dodgeX / mag).coerceIn(-1f, 1f)
            dodgeY = (dodgeY / mag).coerceIn(-1f, 1f)
            return Decision(dodgeX, dodgeY, shouldSwing = false, isDodging = true, isRoundComplete = false, statusLabel = "DODGE!")
        }

        // Priority 2: Move smoothly toward nearest gourd/lantern, then "Turn to swing!" when beside it
        val swingReachPx = w * 0.165f
        if (targetCount > 0) {
            val globalRedX = if (redCount > 0) redSumX / redCount else -9999f
            val globalRedY = if (redCount > 0) redSumY / redCount else -9999f

            var bestIdx = -1
            var bestScore = -1e9f
            for (i in 0 until targetCount) {
                val tx = targetXs[i]
                val ty = targetYs[i]
                val distToFarmer = hypot(tx - farmerX, ty - farmerY)
                if (distToFarmer < 20f) continue
                val distToRed = if (redCount > 0) hypot(tx - globalRedX, ty - globalRedY) else 999f
                val hazardPenalty = if (distToRed < 200f) (200f - distToRed) * 4.5f else 0f
                val score = targetWeights[i] - distToFarmer - hazardPenalty
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }

            if (bestIdx >= 0) {
                val dx = targetXs[bestIdx] - farmerX
                val dy = targetYs[bestIdx] - farmerY
                val dist = hypot(dx, dy).coerceAtLeast(1f)
                val besideTarget = dist <= swingReachPx
                val scale = if (besideTarget) 0.45f else (dist / 115f).coerceIn(0.65f, 1.0f)
                return Decision(
                    steerX = (dx / dist) * scale,
                    steerY = (dy / dist) * scale,
                    shouldSwing = besideTarget,
                    isDodging = false,
                    isRoundComplete = false,
                    statusLabel = if (besideTarget) "SLICE!" else "MOVE"
                )
            }
        }

        // Priority 3: Smooth circular patrol while waiting for spawns
        patrolAngle += 0.22f
        val patrolX = w * 0.50f + cos(patrolAngle) * (w * 0.25f)
        val patrolY = h * 0.47f + sin(patrolAngle * 0.7f) * (h * 0.13f)
        val pdx = patrolX - farmerX
        val pdy = patrolY - farmerY
        val pdist = hypot(pdx, pdy).coerceAtLeast(1f)
        return Decision(
            steerX = (pdx / pdist) * 0.75f,
            steerY = (pdy / pdist) * 0.75f,
            shouldSwing = false,
            isDodging = false,
            isRoundComplete = false,
            statusLabel = "SWEEP"
        )
    }
}

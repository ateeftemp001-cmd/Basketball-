package com.ateef.dunkflow

import java.util.Arrays
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Vision + decision logic for the Gourdfall auto-player.
 *
 * The brain works on a down-scaled ARGB pixel grid (GRID_W wide). All scratch memory is reused,
 * so analyze() performs zero allocations per frame once the first frame has sized the buffers.
 */
class GourdfallAutoBrain {

    companion object {
        const val GRID_W = 360          // analysis grid width in pixels (height follows aspect ratio)
        const val CELL = 10             // target-bucket size in grid pixels

        const val STATUS_HUNT = "HUNT"
        const val STATUS_SLICE = "SLICE!"
        const val STATUS_DODGE = "DODGE!"
        const val STATUS_SWEEP = "SWEEP"

        // ---- Tunables -------------------------------------------------------------------------
        private const val HUD_TOP_FRAC = 0.09f          // ignore top HUD / overlay bar
        private const val FARMER_EXCLUDE_FRAC = 0.045f  // ignore harvest-colored pixels on the farmer
        private const val DANGER_RADIUS_FRAC = 0.24f    // red inside this radius triggers a dodge
        private const val SLASH_RANGE_FRAC = 0.17f      // target closer than this => SLICE!
        private const val RED_MIN_PIXELS = 8
        private const val FARMER_MIN_PIXELS = 12
        private const val CELL_MIN_PIXELS = 3
        private const val BACKGROUND_FRAC = 0.10f       // a color covering >10% of the arena is background
        private const val DODGE_HOLD_FRAMES = 4
        private const val ROUND_CONFIRM_FRAMES = 2

        private const val CARD_TOP_FRAC = 0.75f
        private const val CARD_BOTTOM_FRAC = 0.89f
        private const val CARD_X0_FRAC = 0.20f
        private const val CARD_X1_FRAC = 0.80f

        private const val HUNT_WHIP = 1.0472f           // 60 deg
        private const val SLICE_WHIP = 1.5708f          // 90 deg
        private const val DODGE_WHIP = 0.4363f          // 25 deg
    }

    // ---- Published state (read from the main thread) ------------------------------------------
    @Volatile var status: String = STATUS_HUNT
        private set
    @Volatile var heading: Float = (-Math.PI / 2).toFloat()   // screen angle, radians (0 = right, -pi/2 = up)
        private set
    @Volatile var fast: Boolean = true

    val stepMs: Long get() = if (fast) 46L else 78L
    val scanIntervalMs: Long get() = if (fast) 115L else 170L

    // ---- Reusable buffers ----------------------------------------------------------------------
    private var pixelBuf = IntArray(0)
    private var goldC = IntArray(0)
    private var orangeC = IntArray(0)
    private var greenC = IntArray(0)

    // ---- Tracking state ------------------------------------------------------------------------
    private var farmerX = 0f
    private var farmerY = 0f
    private var farmerKnown = false
    private var prevCellX = -1
    private var prevCellY = -1
    private var dodgeHold = 0
    private var dodgeHeading = 0f
    private var sweepAngle = 0f
    private var roundHits = 0
    private var whipSign = 1f

    fun ensureBuffer(n: Int): IntArray {
        if (pixelBuf.size < n) pixelBuf = IntArray(n)
        return pixelBuf
    }

    fun reset() {
        farmerKnown = false
        prevCellX = -1
        prevCellY = -1
        dodgeHold = 0
        roundHits = 0
        sweepAngle = 0f
        status = STATUS_HUNT
    }

    /** Returns the next finger aim angle (radians). Alternating sign produces the sharp whip turns. */
    fun nextAimAngle(): Float {
        whipSign = -whipSign
        val amp = when (status) {
            STATUS_DODGE -> DODGE_WHIP
            STATUS_SLICE -> SLICE_WHIP
            else -> HUNT_WHIP
        }
        return heading + whipSign * amp
    }

    private fun ensureCells(n: Int) {
        if (goldC.size < n) {
            goldC = IntArray(n)
            orangeC = IntArray(n)
            greenC = IntArray(n)
        }
    }

    /**
     * Scans one frame. Returns true once the white "Round complete" card has been confirmed.
     */
    fun analyze(px: IntArray, gw: Int, gh: Int): Boolean {
        val cw = (gw + CELL - 1) / CELL
        val ch = (gh + CELL - 1) / CELL
        val cellCount = cw * ch
        ensureCells(cellCount)
        Arrays.fill(goldC, 0, cellCount, 0)
        Arrays.fill(orangeC, 0, cellCount, 0)
        Arrays.fill(greenC, 0, cellCount, 0)

        val yMin = (gh * HUD_TOP_FRAC).toInt()
        val prevFx = if (farmerKnown) farmerX else gw * 0.5f
        val prevFy = if (farmerKnown) farmerY else gh * 0.5f
        val exR = gw * FARMER_EXCLUDE_FRAC
        val exR2 = exR * exR
        val dgR = gw * DANGER_RADIUS_FRAC
        val dgR2 = dgR * dgR

        var cyanN = 0
        var cyanSx = 0L
        var cyanSy = 0L

        var redN = 0
        var rSx = 0.0
        var rSy = 0.0
        var rSxx = 0.0
        var rSyy = 0.0
        var rSxy = 0.0

        var goldTotal = 0
        var orangeTotal = 0
        var greenTotal = 0

        val bandTop = (gh * CARD_TOP_FRAC).toInt()
        val bandBot = (gh * CARD_BOTTOM_FRAC).toInt()
        val wx0 = (gw * CARD_X0_FRAC).toInt()
        val wx1 = (gw * CARD_X1_FRAC).toInt()
        var cardRows = 0

        for (y in yMin until gh) {
            val inBand = y in bandTop..bandBot
            var whiteRow = 0
            val rowBase = y * gw
            val cellRow = (y / CELL) * cw
            for (x in 0 until gw) {
                val p = px[rowBase + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF

                if (inBand && x >= wx0 && x < wx1 && r >= 235 && g >= 235 && b >= 235) whiteRow++

                // Farmer ring (cyan/teal)
                if (r < 110 && g > 165 && b > 175) {
                    cyanN++
                    cyanSx += x
                    cyanSy += y
                    continue
                }

                // Hazards (red)
                if (r > 198 && g < 65 && b < 65) {
                    val dx = x - prevFx
                    val dy = y - prevFy
                    if (dx * dx + dy * dy <= dgR2) {
                        redN++
                        rSx += x
                        rSy += y
                        rSxx += x.toDouble() * x
                        rSyy += y.toDouble() * y
                        rSxy += x.toDouble() * y
                    }
                    continue
                }

                // Harvest targets
                val cls = when {
                    r > 215 && g > 175 && b < 95 -> 1                       // golden
                    r > 195 && g in 80..165 && b < 75 -> 2                  // orange pumpkin
                    g > 155 && r < 130 && b < 115 -> 3                      // green gourd
                    else -> 0
                }
                if (cls == 0) continue
                val dx = x - prevFx
                val dy = y - prevFy
                if (dx * dx + dy * dy < exR2) continue
                val idx = cellRow + x / CELL
                when (cls) {
                    1 -> { goldC[idx]++; goldTotal++ }
                    2 -> { orangeC[idx]++; orangeTotal++ }
                    else -> { greenC[idx]++; greenTotal++ }
                }
            }
            if (inBand && whiteRow * 2 > (wx1 - wx0)) cardRows++
        }

        // ---- Round complete card ----
        val bandRows = bandBot - bandTop + 1
        val card = bandRows > 0 && cardRows * 100 >= bandRows * 55
        roundHits = if (card) roundHits + 1 else 0
        if (roundHits >= ROUND_CONFIRM_FRAMES) return true

        // ---- Farmer tracking ----
        if (cyanN >= FARMER_MIN_PIXELS) {
            val nx = cyanSx.toFloat() / cyanN
            val ny = cyanSy.toFloat() / cyanN
            if (farmerKnown) {
                farmerX = farmerX * 0.4f + nx * 0.6f
                farmerY = farmerY * 0.4f + ny * 0.6f
            } else {
                farmerX = nx
                farmerY = ny
                farmerKnown = true
            }
        } else if (!farmerKnown) {
            farmerX = gw * 0.5f
            farmerY = gh * 0.5f
        }
        val fx = farmerX
        val fy = farmerY

        // ---- Hazard dodge ----
        if (redN >= RED_MIN_PIXELS) {
            val mx = (rSx / redN).toFloat()
            val my = (rSy / redN).toFloat()
            val vx = (rSxx / redN - mx.toDouble() * mx).toFloat()
            val vy = (rSyy / redN - my.toDouble() * my).toFloat()
            val cov = (rSxy / redN - mx.toDouble() * my).toFloat()
            val half = (vx + vy) * 0.5f
            val tmp = sqrt(((vx - vy) * 0.5f) * ((vx - vy) * 0.5f) + cov * cov)
            val lineness = if (half > 1e-6f) tmp / half else 0f

            var ax = fx - mx
            var ay = fy - my
            var al = sqrt(ax * ax + ay * ay)
            if (al < 1e-3f) {
                ax = gw * 0.5f - fx
                ay = gh * 0.5f - fy
                al = sqrt(ax * ax + ay * ay)
                if (al < 1e-3f) { ax = 0f; ay = -1f; al = 1f }
            }
            ax /= al
            ay /= al

            val dirX: Float
            val dirY: Float
            if (lineness > 0.6f && redN >= 20) {
                // Telegraph line: step perpendicular to the lane.
                val th = 0.5f * atan2(2f * cov, vx - vy)
                val nx = -sin(th)
                val ny = cos(th)
                val sPos = scoreDir(nx, ny, ax, ay, fx, fy, gw, gh)
                val sNeg = scoreDir(-nx, -ny, ax, ay, fx, fy, gw, gh)
                if (sPos >= sNeg) { dirX = nx; dirY = ny } else { dirX = -nx; dirY = -ny }
            } else {
                // Pellet / small blob: sidestep 90 deg from the approach vector, biased away.
                val px1 = -ay
                val py1 = ax
                val sPos = scoreDir(px1, py1, ax, ay, fx, fy, gw, gh)
                val sNeg = scoreDir(-px1, -py1, ax, ay, fx, fy, gw, gh)
                val sx = if (sPos >= sNeg) px1 else -px1
                val sy = if (sPos >= sNeg) py1 else -py1
                val bx = sx + ax * 0.5f
                val by = sy + ay * 0.5f
                val bl = sqrt(bx * bx + by * by)
                dirX = if (bl > 1e-3f) bx / bl else sx
                dirY = if (bl > 1e-3f) by / bl else sy
            }
            dodgeHeading = atan2(dirY, dirX)
            dodgeHold = DODGE_HOLD_FRAMES
            heading = dodgeHeading
            status = STATUS_DODGE
            return false
        }
        if (dodgeHold > 0) {
            dodgeHold--
            heading = dodgeHeading
            status = STATUS_DODGE
            return false
        }

        // ---- Target selection ----
        val scanned = (gh - yMin) * gw
        val bgLimit = (scanned * BACKGROUND_FRAC).toInt()
        val goldBg = goldTotal > bgLimit
        val orangeBg = orangeTotal > bgLimit
        val greenBg = greenTotal > bgLimit

        var best = 0f
        var bestX = 0f
        var bestY = 0f
        var bestCx = -1
        var bestCy = -1
        val distScale = 0.2f * gw

        for (cy in 0 until ch) {
            for (cx in 0 until cw) {
                val i = cy * cw + cx
                val gC = if (goldBg) 0 else goldC[i]
                val oC = if (orangeBg) 0 else orangeC[i]
                val grC = if (greenBg) 0 else greenC[i]
                if (gC + oC + grC < CELL_MIN_PIXELS) continue
                val tx = (cx + 0.5f) * CELL
                val ty = (cy + 0.5f) * CELL
                val dx = tx - fx
                val dy = ty - fy
                val dist = sqrt(dx * dx + dy * dy)
                val wsum = gC * 3f + oC + grC
                var s = min(wsum, 80f) / (1f + dist / distScale)
                if (gC >= CELL_MIN_PIXELS) s *= 1.5f
                if (prevCellX >= 0 && abs(cx - prevCellX) <= 2 && abs(cy - prevCellY) <= 2) s *= 1.3f
                if (s > best) {
                    best = s
                    bestX = tx
                    bestY = ty
                    bestCx = cx
                    bestCy = cy
                }
            }
        }

        if (bestCx >= 0) {
            prevCellX = bestCx
            prevCellY = bestCy
            val dx = bestX - fx
            val dy = bestY - fy
            val dist = sqrt(dx * dx + dy * dy)
            heading = atan2(dy, dx)
            status = if (dist < gw * SLASH_RANGE_FRAC) STATUS_SLICE else STATUS_HUNT
        } else {
            prevCellX = -1
            prevCellY = -1
            sweepAngle += 0.12f
            val sx = gw * 0.5f + gw * 0.30f * cos(sweepAngle)
            val sy = gh * 0.5f + gw * 0.30f * sin(sweepAngle)
            heading = atan2(sy - fy, sx - fx)
            status = STATUS_SWEEP
        }
        return false
    }

    /** Higher is better: away from the hazard, toward arena center, not into walls. */
    private fun scoreDir(dx: Float, dy: Float, ax: Float, ay: Float, fx: Float, fy: Float, gw: Int, gh: Int): Float {
        var cxv = gw * 0.5f - fx
        var cyv = gh * 0.5f - fy
        val cl = sqrt(cxv * cxv + cyv * cyv)
        if (cl > 1e-3f) {
            cxv /= cl
            cyv /= cl
        }
        var s = (dx * ax + dy * ay) + 0.6f * (dx * cxv + dy * cyv)
        val probe = gw * 0.22f
        val px = fx + dx * probe
        val py = fy + dy * probe
        if (px < gw * 0.06f || px > gw * 0.94f || py < gh * 0.12f || py > gh * 0.92f) s -= 2f
        return s
    }
}

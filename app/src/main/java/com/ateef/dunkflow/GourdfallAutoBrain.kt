package com.ateef.dunkflow

import java.util.Arrays
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Vision + decision logic for the Gourdfall auto-player (v2).
 *
 * Fixes over v1 (calibrated on real Gourdfall screen recordings):
 *  - Orange fence POSTS around the rim were detected as pumpkins -> farmer stuck at the rim.
 *    Targets are now connected blobs that must be "fat" (posts are thin) and inside the arena.
 *  - Light grass matched the "green gourd" rule -> green rule tightened, blob-filtered.
 *  - Red scarf on the farmer sprite caused permanent DODGE -> red near the farmer is ignored
 *    and a dodge needs 2 consecutive frames.
 *  - Gold aura ring around the farmer and gold tutorial text are rejected.
 *  - Arena (green ellipse) is measured every frame, so the camera moving does not matter.
 *  - Anti-stuck: no movement for ~1.3 s -> blacklist target, head to arena center.
 *  - "Round complete" card detected by white run length (card sits ~71-80% of screen height).
 *
 * All scratch memory is reused: zero per-frame allocations after the first frame.
 */
class GourdfallAutoBrain {

    companion object {
        const val GRID_W = 360
        const val CELL = 4

        const val STATUS_HUNT = "HUNT"
        const val STATUS_SLICE = "SLICE!"
        const val STATUS_DODGE = "DODGE!"
        const val STATUS_SWEEP = "SWEEP"

        // ---- Tunables -------------------------------------------------------------------------
        private const val HUD_TOP_FRAC = 0.12f          // overlay bar + hearts/score
        private const val SPRITE_HALF_W_FRAC = 0.075f   // farmer sprite box (hat sits ~35px above the ring)
        private const val SPRITE_UP_FRAC = 0.15f
        private const val SPRITE_DOWN_FRAC = 0.04f
        private const val MAX_ASPECT = 2.4f             // text lines / posts are long and thin
        private const val RED_EXCLUDE_FRAC = 0.085f     // farmer's red scarf lives inside this radius
        private const val DANGER_RADIUS_FRAC = 0.30f
        private const val SLASH_RANGE_FRAC = 0.16f
        private const val RED_MIN_PIXELS = 14
        private const val RED_CONFIRM_FRAMES = 2
        private const val FARMER_MIN_PIXELS = 8
        private const val CELL_ON = 4                   // of CELL*CELL=16 pixels
        private const val MIN_BLOB_PX = 18              // posts are ~5-8 px wide, pumpkins ~30
        private const val ORANGE_MIN_AREA = 150
        private const val GOLD_MIN_AREA = 50
        private const val MAX_BLOB_FRAC = 0.40f         // bigger = aura / background
        private const val RIM_LIMIT = 0.80f             // targets beyond this (ellipse^2) are ignored
        private const val RIM_WARN = 0.55f
        private const val DODGE_HOLD_FRAMES = 4
        private const val ROUND_CONFIRM_FRAMES = 2
        private const val STUCK_FRAMES = 14
        private const val ESCAPE_FRAMES = 8
        private const val BLACKLIST_FRAMES = 30

        private const val CARD_TOP_FRAC = 0.62f
        private const val CARD_BOTTOM_FRAC = 0.92f
        private const val CARD_X0_FRAC = 0.25f
        private const val CARD_X1_FRAC = 0.75f
        private const val CARD_MIN_RUN_FRAC = 0.04f

        private const val HUNT_WHIP = 1.0472f           // 60 deg
        private const val SLICE_WHIP = 1.5708f          // 90 deg
        private const val DODGE_WHIP = 0.4363f          // 25 deg
    }

    @Volatile var status: String = STATUS_HUNT
        private set
    @Volatile var heading: Float = (-Math.PI / 2).toFloat()
        private set
    @Volatile var fast: Boolean = true

    val stepMs: Long get() = if (fast) 40L else 70L
    val scanIntervalMs: Long get() = if (fast) 90L else 150L

    // ---- Reusable buffers ----
    private var pixelBuf = IntArray(0)
    private var goldC = IntArray(0)
    private var orangeC = IntArray(0)
    private var greenC = IntArray(0)
    private var visit = IntArray(0)
    private var stack = IntArray(0)
    private var rowCnt = IntArray(0)
    private var colCnt = IntArray(0)
    private var stamp = 0

    // ---- Tracking state ----
    private var farmerX = 0f
    private var farmerY = 0f
    private var farmerKnown = false
    private var arenaCx = 0f
    private var arenaCy = 0f
    private var arenaRx = 1f
    private var arenaRy = 1f
    private var arenaKnown = false
    private var prevTX = -1f
    private var prevTY = -1f
    private var blX = -1000f
    private var blY = -1000f
    private var blFrames = 0
    private var stuckRefX = -1000f
    private var stuckRefY = -1000f
    private var stuckFrames = 0
    private var escapeFrames = 0
    private var dodgeHold = 0
    private var dodgeHeading = 0f
    private var redFrames = 0
    private var sweepAngle = 0f
    private var roundHits = 0
    private var whipSign = 1f

    private var bestScore = 0f
    private var bestX = -1f
    private var bestY = -1f

    fun ensureBuffer(n: Int): IntArray {
        if (pixelBuf.size < n) pixelBuf = IntArray(n)
        return pixelBuf
    }

    fun reset() {
        farmerKnown = false
        arenaKnown = false
        prevTX = -1f
        prevTY = -1f
        blFrames = 0
        stuckRefX = -1000f
        stuckRefY = -1000f
        stuckFrames = 0
        escapeFrames = 0
        dodgeHold = 0
        redFrames = 0
        roundHits = 0
        sweepAngle = 0f
        status = STATUS_HUNT
    }

    /** Next finger aim angle (radians). Alternating sign produces the sharp whip turns. */
    fun nextAimAngle(): Float {
        whipSign = -whipSign
        val amp = when (status) {
            STATUS_DODGE -> DODGE_WHIP
            STATUS_SLICE -> SLICE_WHIP
            else -> HUNT_WHIP
        }
        return heading + whipSign * amp
    }

    private fun ensureCells(n: Int, gw: Int, gh: Int) {
        if (goldC.size < n) {
            goldC = IntArray(n)
            orangeC = IntArray(n)
            greenC = IntArray(n)
            visit = IntArray(n)
            stack = IntArray(n)
        }
        if (colCnt.size < gw) colCnt = IntArray(gw)
        if (rowCnt.size < gh) rowCnt = IntArray(gh)
    }

    private fun arenaNorm(x: Float, y: Float): Float {
        val dx = (x - arenaCx) / arenaRx
        val dy = (y - arenaCy) / arenaRy
        return dx * dx + dy * dy
    }

    private fun updateArena(gw: Int, gh: Int, yMin: Int) {
        var x0 = -1
        var x1 = -1
        var y0 = -1
        var y1 = -1
        for (x in 0 until gw) if (colCnt[x] >= 20) { if (x0 < 0) x0 = x; x1 = x }
        for (y in yMin until gh) if (rowCnt[y] >= 20) { if (y0 < 0) y0 = y; y1 = y }
        var cx = gw * 0.5f
        var cy = gh * 0.52f
        var rx = gw * 0.5f
        var ry = gh * 0.27f
        if (x0 >= 0 && y0 >= 0 && (x1 - x0) > gw * 0.3f && (y1 - y0) > gh * 0.15f) {
            rx = max((x1 - x0) * 0.5f, gw * 0.46f)
            ry = (y1 - y0) * 0.5f
            cy = (y0 + y1) * 0.5f
            cx = when {
                x0 <= 1 && x1 >= gw - 2 -> gw * 0.5f
                x0 <= 1 -> x1 - rx
                x1 >= gw - 2 -> x0 + rx
                else -> (x0 + x1) * 0.5f
            }
        }
        if (arenaKnown) {
            arenaCx = arenaCx * 0.5f + cx * 0.5f
            arenaCy = arenaCy * 0.5f + cy * 0.5f
            arenaRx = arenaRx * 0.5f + rx * 0.5f
            arenaRy = arenaRy * 0.5f + ry * 0.5f
        } else {
            arenaCx = cx
            arenaCy = cy
            arenaRx = rx
            arenaRy = ry
            arenaKnown = true
        }
    }

    /** Returns true once the white "Round complete" card is confirmed. */
    fun analyze(px: IntArray, gw: Int, gh: Int): Boolean {
        val cw = (gw + CELL - 1) / CELL
        val ch = (gh + CELL - 1) / CELL
        val cellCount = cw * ch
        ensureCells(cellCount, gw, gh)
        Arrays.fill(goldC, 0, cellCount, 0)
        Arrays.fill(orangeC, 0, cellCount, 0)
        Arrays.fill(greenC, 0, cellCount, 0)
        Arrays.fill(rowCnt, 0, gh, 0)
        Arrays.fill(colCnt, 0, gw, 0)

        val yMin = (gh * HUD_TOP_FRAC).toInt()
        val prevFx = if (farmerKnown) farmerX else gw * 0.5f
        val prevFy = if (farmerKnown) farmerY else gh * 0.6f
        val spW = gw * SPRITE_HALF_W_FRAC
        val spUp = gw * SPRITE_UP_FRAC
        val spDown = gw * SPRITE_DOWN_FRAC
        val redEx = gw * RED_EXCLUDE_FRAC
        val redEx2 = redEx * redEx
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

        val bandTop = (gh * CARD_TOP_FRAC).toInt()
        val bandBot = (gh * CARD_BOTTOM_FRAC).toInt()
        val wx0 = (gw * CARD_X0_FRAC).toInt()
        val wx1 = (gw * CARD_X1_FRAC).toInt()
        var curRun = 0
        var bestRun = 0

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

                // Hazards (red) - ignore the farmer's own red scarf
                if (r > 198 && g < 65 && b < 65) {
                    val dx = x - prevFx
                    val dy = y - prevFy
                    val d2 = dx * dx + dy * dy
                    if (d2 > redEx2 && d2 <= dgR2) {
                        redN++
                        rSx += x
                        rSy += y
                        rSxx += x.toDouble() * x
                        rSyy += y.toDouble() * y
                        rSxy += x.toDouble() * y
                    }
                    continue
                }

                // Harvest colors
                val cls = when {
                    r > 215 && g > 175 && b < 95 -> 1                  // golden
                    r > 195 && g in 80..165 && b < 75 -> 2             // orange
                    g > 190 && r < 115 && b < 95 -> 3                  // vivid green gourd (NOT grass)
                    else -> 0
                }
                if (cls != 0) {
                    val dx = x - prevFx
                    val dy = y - prevFy
                    val onSprite = dx > -spW && dx < spW && dy > -spUp && dy < spDown
                    if (!onSprite) {
                        val idx = cellRow + x / CELL
                        when (cls) {
                            1 -> goldC[idx]++
                            2 -> orangeC[idx]++
                            else -> greenC[idx]++
                        }
                    }
                    continue
                }

                // Arena grass (used only to measure the arena ellipse)
                if (r < 80 && g in 110..175 && b in 75..125 && g - r > 60 && g - b > 20) {
                    rowCnt[y]++
                    colCnt[x]++
                }
            }
            if (inBand) {
                if (whiteRow * 10 > (wx1 - wx0) * 6) {
                    curRun++
                    if (curRun > bestRun) bestRun = curRun
                } else {
                    curRun = 0
                }
            }
        }

        // ---- Round complete card ----
        val card = bestRun >= (gh * CARD_MIN_RUN_FRAC).toInt() && bestRun > 0
        roundHits = if (card) roundHits + 1 else 0
        if (roundHits >= ROUND_CONFIRM_FRAMES) return true

        // ---- Arena ----
        updateArena(gw, gh, yMin)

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
            farmerX = arenaCx
            farmerY = arenaCy
        }
        val fx = farmerX
        val fy = farmerY

        // ---- Hazard dodge ----
        redFrames = if (redN >= RED_MIN_PIXELS) redFrames + 1 else 0
        if (redFrames >= RED_CONFIRM_FRAMES) {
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
                ax = arenaCx - fx
                ay = arenaCy - fy
                al = sqrt(ax * ax + ay * ay)
                if (al < 1e-3f) { ax = 0f; ay = -1f; al = 1f }
            }
            ax /= al
            ay /= al

            val dirX: Float
            val dirY: Float
            if (lineness > 0.6f && redN >= 20) {
                val th = 0.5f * atan2(2f * cov, vx - vy)
                val nx = -sin(th)
                val ny = cos(th)
                val sPos = scoreDir(nx, ny, ax, ay, fx, fy, gw, gh)
                val sNeg = scoreDir(-nx, -ny, ax, ay, fx, fy, gw, gh)
                if (sPos >= sNeg) { dirX = nx; dirY = ny } else { dirX = -nx; dirY = -ny }
            } else {
                val qx = -ay
                val qy = ax
                val sPos = scoreDir(qx, qy, ax, ay, fx, fy, gw, gh)
                val sNeg = scoreDir(-qx, -qy, ax, ay, fx, fy, gw, gh)
                val sx = if (sPos >= sNeg) qx else -qx
                val sy = if (sPos >= sNeg) qy else -qy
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

        // ---- Anti-stuck ----
        val mvx = fx - stuckRefX
        val mvy = fy - stuckRefY
        val moveThr = gw * 0.02f
        if (mvx * mvx + mvy * mvy > moveThr * moveThr) {
            stuckFrames = 0
            stuckRefX = fx
            stuckRefY = fy
        } else {
            stuckFrames++
        }
        if (stuckFrames >= STUCK_FRAMES) {
            stuckFrames = 0
            stuckRefX = fx
            stuckRefY = fy
            if (prevTX >= 0f) {
                blX = prevTX
                blY = prevTY
                blFrames = BLACKLIST_FRAMES
            }
            prevTX = -1f
            prevTY = -1f
            escapeFrames = ESCAPE_FRAMES
        }
        if (escapeFrames > 0) {
            escapeFrames--
            heading = atan2(arenaCy - fy, arenaCx - fx)
            status = STATUS_SWEEP
            return false
        }
        if (blFrames > 0) blFrames--

        // ---- Target selection (blobs, not pixels) ----
        bestScore = 0f
        bestX = -1f
        bestY = -1f
        considerBlobs(goldC, cw, ch, gw, GOLD_MIN_AREA, 2.5f, true, fx, fy)
        considerBlobs(orangeC, cw, ch, gw, ORANGE_MIN_AREA, 1.0f, false, fx, fy)
        considerBlobs(greenC, cw, ch, gw, ORANGE_MIN_AREA, 1.2f, false, fx, fy)

        if (bestX >= 0f) {
            prevTX = bestX
            prevTY = bestY
            val dx = bestX - fx
            val dy = bestY - fy
            val dist = sqrt(dx * dx + dy * dy)
            heading = atan2(dy, dx)
            if (dist < gw * SLASH_RANGE_FRAC) {
                status = STATUS_SLICE
            } else {
                status = STATUS_HUNT
                rimSteer(fx, fy)
            }
        } else {
            prevTX = -1f
            prevTY = -1f
            sweepAngle += 0.12f
            val sx = arenaCx + 0.45f * arenaRx * cos(sweepAngle)
            val sy = arenaCy + 0.45f * arenaRy * sin(sweepAngle)
            heading = atan2(sy - fy, sx - fx)
            status = STATUS_SWEEP
            rimSteer(fx, fy)
        }
        return false
    }

    /** Pull the heading inward when the farmer is near the rim and heading outward/along it. */
    private fun rimSteer(fx: Float, fy: Float) {
        val n = arenaNorm(fx, fy)
        if (n < RIM_WARN) return
        var ix = arenaCx - fx
        var iy = arenaCy - fy
        val il = sqrt(ix * ix + iy * iy)
        if (il < 1e-3f) return
        ix /= il
        iy /= il
        val hx = cos(heading)
        val hy = sin(heading)
        if (hx * ix + hy * iy < 0.3f) {
            val k = if (n > 0.85f) 3f else 1.5f
            heading = atan2(hy + k * iy, hx + k * ix)
        }
    }

    /** Finds connected blobs in a cell-count grid and keeps the best-scoring valid one. */
    private fun considerBlobs(
        cnt: IntArray, cw: Int, ch: Int, gw: Int,
        minArea: Int, weight: Float, gold: Boolean, fx: Float, fy: Float
    ) {
        stamp++
        val total = cw * ch
        val distScale = 0.25f * gw
        val spW = gw * SPRITE_HALF_W_FRAC
        for (start in 0 until total) {
            if (cnt[start] < CELL_ON || visit[start] == stamp) continue
            var sp = 0
            stack[sp++] = start
            visit[start] = stamp
            var area = 0
            var minX = cw
            var maxX = -1
            var minY = ch
            var maxY = -1
            var sx = 0L
            var sy = 0L
            while (sp > 0) {
                val c = stack[--sp]
                val cx = c % cw
                val cy = c / cw
                val n = cnt[c]
                area += n
                sx += (cx * n).toLong()
                sy += (cy * n).toLong()
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy
                for (ny in cy - 1..cy + 1) {
                    if (ny < 0 || ny >= ch) continue
                    for (nx in cx - 1..cx + 1) {
                        if (nx < 0 || nx >= cw) continue
                        val ni = ny * cw + nx
                        if (visit[ni] != stamp && cnt[ni] >= CELL_ON) {
                            visit[ni] = stamp
                            stack[sp++] = ni
                        }
                    }
                }
            }
            if (area < minArea) continue
            val bw = (maxX - minX + 1) * CELL
            val bh = (maxY - minY + 1) * CELL
            if (min(bw, bh) < MIN_BLOB_PX) continue               // thin = fence post / text / flower
            if (max(bw, bh) > gw * MAX_BLOB_FRAC) continue         // huge = aura / background
            val bcx = (sx.toFloat() / area + 0.5f) * CELL
            val bcy = (sy.toFloat() / area + 0.5f) * CELL
            val dfx = bcx - fx
            val dfy = bcy - fy
            val dist = sqrt(dfx * dfx + dfy * dfy)
            if (max(bw, bh).toFloat() > MAX_ASPECT * min(bw, bh)) continue   // long thin shape
            if (dfx > -spW * 1.3f && dfx < spW * 1.3f && dfy > -gw * SPRITE_UP_FRAC * 1.3f && dfy < gw * SPRITE_DOWN_FRAC * 1.3f) continue  // farmer's hat
            if (gold && dist < gw * 0.10f) continue                // concentric aura ring
            if (arenaNorm(bcx, bcy) > RIM_LIMIT) continue          // rim decorations / outside arena
            if (blFrames > 0 && abs(bcx - blX) < 20f && abs(bcy - blY) < 20f) continue
            var s = weight * min(area, 1200).toFloat() / (1f + dist / distScale)
            if (prevTX >= 0f && abs(bcx - prevTX) < 14f && abs(bcy - prevTY) < 14f) s *= 1.3f
            if (s > bestScore) {
                bestScore = s
                bestX = bcx
                bestY = bcy
            }
        }
    }

    /** Higher is better: away from hazard, toward arena center, not into the rim. */
    private fun scoreDir(dx: Float, dy: Float, ax: Float, ay: Float, fx: Float, fy: Float, gw: Int, gh: Int): Float {
        var cxv = arenaCx - fx
        var cyv = arenaCy - fy
        val cl = sqrt(cxv * cxv + cyv * cyv)
        if (cl > 1e-3f) {
            cxv /= cl
            cyv /= cl
        }
        var s = (dx * ax + dy * ay) + 0.6f * (dx * cxv + dy * cyv)
        val probe = gw * 0.22f
        if (arenaNorm(fx + dx * probe, fy + dy * probe) > 0.85f) s -= 2f
        return s
    }
}

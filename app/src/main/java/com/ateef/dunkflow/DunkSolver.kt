package com.ateef.dunkflow

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class DetectedCircle(
    val x: Float,
    val y: Float,
    val radius: Float,
    val width: Float,
    val height: Float
)

data class SolveResult(
    val ball: DetectedCircle?,
    val targetHoop: DetectedCircle?,
    val predictedHoop: PointF?,
    val allHoopsBelow: List<DetectedCircle>,
    val bombs: List<DetectedCircle>,
    val stars: List<DetectedCircle>,
    val routedStar: DetectedCircle?,
    val rampPoints: List<PointF>,
    val hoopVx: Float
)

private data class ColorBlob(
    val centerX: Float,
    val centerY: Float,
    val minX: Float,
    val maxX: Float,
    val minY: Float,
    val maxY: Float,
    val sampleCount: Int
) {
    val width: Float get() = max(1f, maxX - minX)
    val height: Float get() = max(1f, maxY - minY)
    val radius: Float get() = max(width, height) * 0.5f
    val aspectRatio: Float get() = width / height
}

class HoopVelocityTracker {
    private var prevX: Float = Float.NaN
    private var prevY: Float = Float.NaN
    private var prevTimeMs: Long = 0L
    private var smoothedVx: Float = 0f

    fun update(hoop: DetectedCircle?, timestampMs: Long): Float {
        if (hoop == null) {
            reset()
            return 0f
        }
        if (!prevX.isNaN() && prevTimeMs > 0L) {
            val dtSec = (timestampMs - prevTimeMs) / 1000f
            val sameHoopVertically = abs(hoop.y - prevY) < 48f
            val plausibleHorizontalStep = abs(hoop.x - prevX) < 220f
            if (dtSec in 0.02f..0.75f && sameHoopVertically && plausibleHorizontalStep) {
                val rawVx = ((hoop.x - prevX) / dtSec).coerceIn(-900f, 900f)
                smoothedVx = if (abs(rawVx) < 15f) {
                    0f
                } else if (smoothedVx == 0f) {
                    rawVx
                } else {
                    smoothedVx * 0.35f + rawVx * 0.65f
                }
            } else {
                smoothedVx = 0f
            }
        }
        prevX = hoop.x
        prevY = hoop.y
        prevTimeMs = timestampMs
        return smoothedVx
    }

    fun reset() {
        prevX = Float.NaN
        prevY = Float.NaN
        prevTimeMs = 0L
        smoothedVx = 0f
    }
}

class FrameStabilityTracker(private val requiredStableFrames: Int = 2) {
    private var prevBallX: Float = Float.NaN
    private var prevBallY: Float = Float.NaN
    private var prevHoopY: Float = Float.NaN
    private var consecutiveStable: Int = 0

    fun recordFrame(ball: DetectedCircle?, targetHoop: DetectedCircle?): Boolean {
        if (ball == null || targetHoop == null) {
            reset()
            return false
        }
        if (!prevBallX.isNaN() && !prevHoopY.isNaN()) {
            val ballStable = abs(ball.x - prevBallX) <= 14f && abs(ball.y - prevBallY) <= 14f
            val hoopYStable = abs(targetHoop.y - prevHoopY) <= 18f
            consecutiveStable = if (ballStable && hoopYStable) consecutiveStable + 1 else 0
        } else {
            consecutiveStable = 0
        }
        prevBallX = ball.x
        prevBallY = ball.y
        prevHoopY = targetHoop.y
        return consecutiveStable >= requiredStableFrames
    }

    fun reset() {
        prevBallX = Float.NaN
        prevBallY = Float.NaN
        prevHoopY = Float.NaN
        consecutiveStable = 0
    }
}

class DunkSolver {

    private val velocityTracker = HoopVelocityTracker()

    fun resetTracking() {
        velocityTracker.reset()
    }

    fun analyzeAndPlan(
        bitmap: Bitmap,
        bombMarginPx: Float,
        excludedRect: RectF?,
        timestampMs: Long = System.currentTimeMillis()
    ): SolveResult {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        return detectFromPixels(pixels, width, height, bombMarginPx, excludedRect, timestampMs)
    }

    internal fun detectFromPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        bombMarginPx: Float,
        excludedRect: RectF?,
        timestampMs: Long
    ): SolveResult {
        val step = 4
        val gw = (width + step - 1) / step
        val gh = (height + step - 1) / step
        val tags = ByteArray(gw * gh)

        val topMargin = max(48, (height * 0.03f).toInt())
        val bottomMargin = max(48, (height * 0.03f).toInt())

        for (gy in 0 until gh) {
            val y = gy * step
            if (y < topMargin || y >= height - bottomMargin) continue
            val rowOffset = y * width
            val gridRowOffset = gy * gw
            for (gx in 0 until gw) {
                val x = gx * step
                if (excludedRect != null && excludedRect.contains(x.toFloat(), y.toFloat())) {
                    continue
                }
                val argb = pixels[rowOffset + x]
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF

                tags[gridRowOffset + gx] = when {
                    isOrangePixel(r, g, b) -> TAG_ORANGE
                    isBombPixel(r, g, b) -> TAG_BOMB
                    isStarPixel(r, g, b) -> TAG_STAR
                    else -> TAG_NONE
                }
            }
        }

        val orangeBlobs = extractBlobs(tags, gw, gh, step, TAG_ORANGE, minSamples = 5)
        val bombBlobs = extractBlobs(tags, gw, gh, step, TAG_BOMB, minSamples = 6)
        val starBlobs = extractBlobs(tags, gw, gh, step, TAG_STAR, minSamples = 3)

        val ballBlob = pickBallBlob(orangeBlobs, width)
        val ball = ballBlob?.toDetectedCircle()

        val hoopsBelow = if (ballBlob != null) {
            val nonBallOrange = orangeBlobs.filter { it !== ballBlob }
            mergeHoopFragments(nonBallOrange)
                .filter { blob ->
                    blob.centerY > ballBlob.centerY + max(24f, ballBlob.height * 0.45f) &&
                        blob.width >= 36f
                }
                .sortedBy { it.centerY }
                .map { it.toDetectedCircle() }
        } else {
            emptyList()
        }

        val targetHoop = hoopsBelow.firstOrNull()

        val bombs = bombBlobs
            .filter { blob ->
                val fill = (blob.sampleCount * step * step) / (blob.width * blob.height)
                blob.width in 26f..190f &&
                    blob.height in 26f..190f &&
                    blob.aspectRatio in 0.55f..1.70f &&
                    fill >= 0.32f
            }
            .map { it.toDetectedCircle() }

        val stars = if (ball != null && targetHoop != null) {
            starBlobs
                .filter { blob ->
                    blob.width in 16f..125f &&
                        blob.height in 16f..125f &&
                        blob.centerY > ball.y + 18f &&
                        blob.centerY < targetHoop.y - 18f
                }
                .map { it.toDetectedCircle() }
        } else {
            emptyList()
        }

        val vx = velocityTracker.update(targetHoop, timestampMs)
        var predictedHoop: PointF? = null
        var routedStar: DetectedCircle? = null
        var rampPoints: List<PointF> = emptyList()

        if (ball != null && targetHoop != null) {
            val leadX = (targetHoop.x + vx * 0.48f).coerceIn(48f, width - 48f)
            predictedHoop = PointF(leadX, targetHoop.y)
            val plan = planRamp(
                ball = ball,
                predictedTarget = predictedHoop,
                bombs = bombs,
                stars = stars,
                bombMarginPx = bombMarginPx,
                screenWidth = width.toFloat()
            )
            rampPoints = plan.first
            routedStar = plan.second
        }

        return SolveResult(
            ball = ball,
            targetHoop = targetHoop,
            predictedHoop = predictedHoop,
            allHoopsBelow = hoopsBelow,
            bombs = bombs,
            stars = stars,
            routedStar = routedStar,
            rampPoints = rampPoints,
            hoopVx = vx
        )
    }

    internal fun planRamp(
        ball: DetectedCircle,
        predictedTarget: PointF,
        bombs: List<DetectedCircle>,
        stars: List<DetectedCircle>,
        bombMarginPx: Float,
        screenWidth: Float
    ): Pair<List<PointF>, DetectedCircle?> {
        val startY = min(ball.y + 34f, predictedTarget.y - 40f)
        val endY = max(startY + 24f, predictedTarget.y - 24f)
        val start = PointF(ball.x.coerceIn(32f, screenWidth - 32f), startY)
        val end = PointF(predictedTarget.x.coerceIn(32f, screenWidth - 32f), endY)

        val blockingBombs = bombs.filter { bomb ->
            pointToSegmentDistance(bomb.x, bomb.y, start.x, start.y, end.x, end.y) < bombMarginPx
        }

        if (blockingBombs.isEmpty()) {
            val candidateStar = findBestStarAlongPath(start, end, stars, bombs, bombMarginPx)
            if (candidateStar != null) {
                val ctrlX = (2f * candidateStar.x - 0.5f * (start.x + end.x))
                    .coerceIn(32f, screenWidth - 32f)
                val ctrlY = 2f * candidateStar.y - 0.5f * (start.y + end.y)
                val ctrl = PointF(ctrlX, ctrlY)
                if (minCurveBombClearance(start, ctrl, end, bombs) >= bombMarginPx) {
                    return listOf(start, ctrl, end) to candidateStar
                }
            }
            return listOf(start, end) to null
        }

        // Generate 3-point quadratic Bezier routes around blocking bombs on left/right sides.
        val dx = end.x - start.x
        val dy = end.y - start.y
        val segLen = hypot(dx, dy).coerceAtLeast(1f)
        val nx = -dy / segLen
        val ny = dx / segLen

        val anchorBomb = blockingBombs.minByOrNull { bomb ->
            pointToSegmentDistance(bomb.x, bomb.y, start.x, start.y, end.x, end.y)
        } ?: blockingBombs.first()

        var bestSafePoints: List<PointF>? = null
        var bestSafeScore = Float.MAX_VALUE
        var bestSafeStar: DetectedCircle? = null

        var bestFallbackPoints: List<PointF>? = null
        var bestFallbackClearance = -1f

        val extraClearances = floatArrayOf(22f, 48f, 78f, 114f, 156f, 204f)
        val sides = floatArrayOf(-1f, 1f)

        for (extra in extraClearances) {
            val targetOffset = bombMarginPx + extra
            for (side in sides) {
                val apexX = anchorBomb.x + nx * side * targetOffset
                val apexY = anchorBomb.y + ny * side * targetOffset
                val ctrlX = (2f * apexX - 0.5f * (start.x + end.x))
                    .coerceIn(28f, screenWidth - 28f)
                val ctrlY = (2f * apexY - 0.5f * (start.y + end.y))
                    .coerceAtLeast(start.y - 80f)
                val ctrl = PointF(ctrlX, ctrlY)

                val minClearance = minCurveBombClearance(start, ctrl, end, bombs)
                val onScreen = isCurveInsideHorizontalBounds(start, ctrl, end, 20f, screenWidth - 20f)
                val arcLen = approximateBezierLength(start, ctrl, end)

                if (minClearance >= bombMarginPx && onScreen) {
                    val bonusStar = stars.firstOrNull { star ->
                        minDistanceToCurve(star.x, star.y, start, ctrl, end) < 45f &&
                            bombs.all { b -> hypot(star.x - b.x, star.y - b.y) >= bombMarginPx }
                    }
                    val score = arcLen - if (bonusStar != null) 45f else 0f
                    if (score < bestSafeScore) {
                        bestSafeScore = score
                        bestSafePoints = listOf(start, ctrl, end)
                        bestSafeStar = bonusStar
                    }
                } else if (onScreen && minClearance > bestFallbackClearance) {
                    bestFallbackClearance = minClearance
                    bestFallbackPoints = listOf(start, ctrl, end)
                }
            }
        }

        // Also test horizontal side detours directly around the bomb cluster if the segment is steep.
        for (extra in extraClearances) {
            val targetOffset = bombMarginPx + extra
            for (side in sides) {
                val apexX = (anchorBomb.x + side * targetOffset).coerceIn(28f, screenWidth - 28f)
                val apexY = anchorBomb.y
                val ctrlX = (2f * apexX - 0.5f * (start.x + end.x)).coerceIn(24f, screenWidth - 24f)
                val ctrlY = 2f * apexY - 0.5f * (start.y + end.y)
                val ctrl = PointF(ctrlX, ctrlY)

                val minClearance = minCurveBombClearance(start, ctrl, end, bombs)
                val onScreen = isCurveInsideHorizontalBounds(start, ctrl, end, 20f, screenWidth - 20f)
                val arcLen = approximateBezierLength(start, ctrl, end)

                if (minClearance >= bombMarginPx && onScreen && arcLen < bestSafeScore) {
                    bestSafeScore = arcLen
                    bestSafePoints = listOf(start, ctrl, end)
                    bestSafeStar = null
                } else if (onScreen && minClearance > bestFallbackClearance) {
                    bestFallbackClearance = minClearance
                    bestFallbackPoints = listOf(start, ctrl, end)
                }
            }
        }

        return when {
            bestSafePoints != null -> bestSafePoints to bestSafeStar
            bestFallbackPoints != null -> bestFallbackPoints to null
            else -> listOf(start, end) to null
        }
    }

    private fun findBestStarAlongPath(
        start: PointF,
        end: PointF,
        stars: List<DetectedCircle>,
        bombs: List<DetectedCircle>,
        bombMarginPx: Float
    ): DetectedCircle? {
        return stars
            .filter { star ->
                star.y > start.y + 18f &&
                    star.y < end.y - 18f &&
                    pointToSegmentDistance(star.x, star.y, start.x, start.y, end.x, end.y) <= 220f &&
                    bombs.all { bomb -> hypot(star.x - bomb.x, star.y - bomb.y) >= bombMarginPx + 18f }
            }
            .minByOrNull { star ->
                pointToSegmentDistance(star.x, star.y, start.x, start.y, end.x, end.y)
            }
    }

    private fun minCurveBombClearance(
        p0: PointF,
        p1: PointF,
        p2: PointF,
        bombs: List<DetectedCircle>
    ): Float {
        if (bombs.isEmpty()) return Float.MAX_VALUE
        var minClearance = Float.MAX_VALUE
        val samples = 24
        for (i in 0..samples) {
            val t = i / samples.toFloat()
            val inv = 1f - t
            val x = inv * inv * p0.x + 2f * inv * t * p1.x + t * t * p2.x
            val y = inv * inv * p0.y + 2f * inv * t * p1.y + t * t * p2.y
            for (bomb in bombs) {
                val d = hypot(x - bomb.x, y - bomb.y)
                if (d < minClearance) minClearance = d
            }
        }
        return minClearance
    }

    private fun minDistanceToCurve(
        tx: Float,
        ty: Float,
        p0: PointF,
        p1: PointF,
        p2: PointF
    ): Float {
        var minD = Float.MAX_VALUE
        val samples = 20
        for (i in 0..samples) {
            val t = i / samples.toFloat()
            val inv = 1f - t
            val x = inv * inv * p0.x + 2f * inv * t * p1.x + t * t * p2.x
            val y = inv * inv * p0.y + 2f * inv * t * p1.y + t * t * p2.y
            val d = hypot(x - tx, y - ty)
            if (d < minD) minD = d
        }
        return minD
    }

    private fun isCurveInsideHorizontalBounds(
        p0: PointF,
        p1: PointF,
        p2: PointF,
        minX: Float,
        maxX: Float
    ): Boolean {
        val samples = 16
        for (i in 0..samples) {
            val t = i / samples.toFloat()
            val inv = 1f - t
            val x = inv * inv * p0.x + 2f * inv * t * p1.x + t * t * p2.x
            if (x < minX || x > maxX) return false
        }
        return true
    }

    private fun approximateBezierLength(p0: PointF, p1: PointF, p2: PointF): Float {
        var len = 0f
        var prevX = p0.x
        var prevY = p0.y
        val samples = 16
        for (i in 1..samples) {
            val t = i / samples.toFloat()
            val inv = 1f - t
            val x = inv * inv * p0.x + 2f * inv * t * p1.x + t * t * p2.x
            val y = inv * inv * p0.y + 2f * inv * t * p1.y + t * t * p2.y
            len += hypot(x - prevX, y - prevY)
            prevX = x
            prevY = y
        }
        return len
    }

    private fun pointToSegmentDistance(
        px: Float,
        py: Float,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float
    ): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 0.0001f) return hypot(px - x1, py - y1)
        val t = (((px - x1) * dx + (py - y1) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = x1 + t * dx
        val projY = y1 + t * dy
        return hypot(px - projX, py - projY)
    }

    private fun pickBallBlob(orangeBlobs: List<ColorBlob>, screenWidth: Int): ColorBlob? {
        val stepArea = 16f // step * step = 4 * 4
        val candidates = orangeBlobs.filter { blob ->
            val fillRatio = (blob.sampleCount * stepArea) / (blob.width * blob.height)
            blob.width in 22f..150f &&
                blob.height in 22f..150f &&
                blob.width < screenWidth * 0.25f &&
                blob.aspectRatio in 0.60f..1.55f &&
                fillRatio >= 0.38f
        }
        // Prefer the highest compact circular orange blob (ball sits above target hoops).
        return candidates.minByOrNull { it.centerY }
    }

    private fun mergeHoopFragments(blobs: List<ColorBlob>): List<ColorBlob> {
        if (blobs.isEmpty()) return emptyList()
        val used = BooleanArray(blobs.size)
        val merged = mutableListOf<ColorBlob>()

        for (i in blobs.indices) {
            if (used[i]) continue
            used[i] = true
            var accMinX = blobs[i].minX
            var accMaxX = blobs[i].maxX
            var accMinY = blobs[i].minY
            var accMaxY = blobs[i].maxY
            var accCount = blobs[i].sampleCount
            var accWeightedX = blobs[i].centerX * blobs[i].sampleCount
            var accWeightedY = blobs[i].centerY * blobs[i].sampleCount

            var changed = true
            while (changed) {
                changed = false
                val curCenterX = accWeightedX / accCount
                val curCenterY = accWeightedY / accCount
                for (j in blobs.indices) {
                    if (used[j]) continue
                    val b = blobs[j]
                    if (abs(b.centerX - curCenterX) < 105f && abs(b.centerY - curCenterY) < 48f) {
                        used[j] = true
                        accMinX = min(accMinX, b.minX)
                        accMaxX = max(accMaxX, b.maxX)
                        accMinY = min(accMinY, b.minY)
                        accMaxY = max(accMaxY, b.maxY)
                        accWeightedX += b.centerX * b.sampleCount
                        accWeightedY += b.centerY * b.sampleCount
                        accCount += b.sampleCount
                        changed = true
                    }
                }
            }

            merged.add(
                ColorBlob(
                    centerX = accWeightedX / accCount,
                    centerY = accWeightedY / accCount,
                    minX = accMinX,
                    maxX = accMaxX,
                    minY = accMinY,
                    maxY = accMaxY,
                    sampleCount = accCount
                )
            )
        }
        return merged
    }

    private fun extractBlobs(
        tags: ByteArray,
        gw: Int,
        gh: Int,
        step: Int,
        targetTag: Byte,
        minSamples: Int
    ): List<ColorBlob> {
        val visited = BooleanArray(tags.size)
        val queue = IntArray(tags.size)
        val blobs = mutableListOf<ColorBlob>()

        for (idx in tags.indices) {
            if (tags[idx] != targetTag || visited[idx]) continue
            var head = 0
            var tail = 0
            queue[tail++] = idx
            visited[idx] = true

            var count = 0
            var sumX = 0f
            var sumY = 0f
            var minX = Float.MAX_VALUE
            var maxX = Float.MIN_VALUE
            var minY = Float.MAX_VALUE
            var maxY = Float.MIN_VALUE

            while (head < tail) {
                val curr = queue[head++]
                val gx = curr % gw
                val gy = curr / gw
                val px = gx * step.toFloat()
                val py = gy * step.toFloat()

                count++
                sumX += px
                sumY += py
                if (px < minX) minX = px
                if (px > maxX) maxX = px
                if (py < minY) minY = py
                if (py > maxY) maxY = py

                for (dy in -1..1) {
                    val ny = gy + dy
                    if (ny < 0 || ny >= gh) continue
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = gx + dx
                        if (nx < 0 || nx >= gw) continue
                        val nIdx = ny * gw + nx
                        if (!visited[nIdx] && tags[nIdx] == targetTag) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }

            if (count >= minSamples) {
                blobs.add(
                    ColorBlob(
                        centerX = sumX / count,
                        centerY = sumY / count,
                        minX = minX,
                        maxX = maxX + step,
                        minY = minY,
                        maxY = maxY + step,
                        sampleCount = count
                    )
                )
            }
        }
        return blobs
    }

    private fun ColorBlob.toDetectedCircle(): DetectedCircle {
        return DetectedCircle(
            x = centerX,
            y = centerY,
            radius = radius,
            width = width,
            height = height
        )
    }

    private fun isOrangePixel(r: Int, g: Int, b: Int): Boolean {
        return r > 195 && g in 70..175 && b < 85 && (r - b) > 110 && (r - g) > 30
    }

    private fun isBombPixel(r: Int, g: Int, b: Int): Boolean {
        return r < 75 && g < 82 && b < 88
    }

    private fun isStarPixel(r: Int, g: Int, b: Int): Boolean {
        return r > 220 && g > 175 && b in 35..110
    }

    companion object {
        private const val TAG_NONE: Byte = 0
        private const val TAG_ORANGE: Byte = 1
        private const val TAG_BOMB: Byte = 2
        private const val TAG_STAR: Byte = 3
    }
}

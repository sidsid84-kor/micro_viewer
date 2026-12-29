package com.microlens.viewer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A fitted circle in full-resolution frame pixels. */
class Circle(
    val cx: Float,
    val cy: Float,
    val r: Float,
    /** Share of the rays whose edge point lies on the fitted circle. */
    val quality: Float,
)

/**
 * One jig bushing.
 *
 * [face] is the outer edge of the flat metal face; the disc inside it is the
 * region of interest. [ring] is the outline of the white plastic ring around
 * it. A bushing is only reported when both are found and their centres agree.
 */
class Bushing(
    val face: Circle,
    val ring: Circle,
    /** Summed edge strength of the edges the match is based on. */
    val score: Float,
) {
    /** Image scale on the face, where the ROI is. */
    val mmPerPx: Float
        get() = BushingDetector.FACE_DIAMETER_MM / (2 * face.r)

    /** Image scale on top of the plastic ring; it is closer to the lens than the face. */
    val ringMmPerPx: Float
        get() = BushingDetector.RING_DIAMETER_MM / (2 * ring.r)
}

/**
 * Finds the bushings of the stacking jig in a grayscale frame.
 *
 * Same method as processing.py of the PC viewer:
 *  1. Edge pixels of a quarter-size image vote for circle centres. Concentric
 *     circles vote for the same point, so this works whichever circles show.
 *  2. Around a candidate centre, the brightness change along the radius must
 *     show the face edge (bright -> dark). It must be supported by other edges
 *     at their known radius ratios: the dark gap between face and plastic, or
 *     the bore and the rim around it. Those are only used inside the detector.
 *  3. The face and the outline of the plastic ring are fitted to the edge
 *     points found on 360 rays.
 *
 * Differences from the PC version, to keep the phone cool: it works on a
 * half-resolution image and does not depend on OpenCV. It remembers the
 * bushings of the previous frame and usually only confirms them, reading only
 * the part of the frame around each one, see [detect].
 * No Android dependency, so it also runs in a plain JVM test.
 *
 * Not thread safe: use one instance from one thread.
 */
class BushingDetector {

    private var halfWidth = 0
    private var halfHeight = 0
    private var half = FloatArray(0)      // 2x2 average of the frame
    private var blurred = FloatArray(0)   // 3x3 box blur of half; see prepareRegion
    private var quarter = FloatArray(0)   // 2x2 average of half, for the seed search
    private var seedImage = FloatArray(0) // 3x3 box blur of quarter
    private var gradientX = FloatArray(0)
    private var gradientY = FloatArray(0)
    private var votes = IntArray(0)
    private var smoothVotes = IntArray(0)
    private val histogram = IntArray(HISTOGRAM_BINS)

    private val cosines = FloatArray(ANGLES) { cos(it * 2 * PI / ANGLES).toFloat() }
    private val sines = FloatArray(ANGLES) { sin(it * 2 * PI / ANGLES).toFloat() }
    private val column = FloatArray(ANGLES)
    private val gradientBuffer = FloatArray(ANGLES * MAX_RADIUS)
    private val profileBuffer = FloatArray(MAX_RADIUS)
    private val polarBuffer = FloatArray(MAX_RADIUS)

    private var previous: List<Bushing> = emptyList()
    private var runs = 0

    // The frame of the current detect() call.
    private var frame = ByteArray(0)
    private var frameWidth = 0
    private var frameStride = 1

    /** Time the last [detect] call spent on each stage, in milliseconds. */
    var lastPrepareMs = 0f
        private set
    var lastSeedMs = 0f
        private set
    var lastFitMs = 0f
        private set

    /**
     * @param gray brightness of the pixels, row by row.
     * @param pixelStride bytes from one pixel to the next: 1 for a plain
     *   grayscale image, 2 for a YUY2 frame (its luma is every even byte).
     * @return the bushings found, ordered left to right.
     */
    /** How the last [detect] call got its result: "tracked", "searched" or "lost, searched". */
    var lastRun = ""
        private set

    fun detect(gray: ByteArray, width: Int, height: Int, pixelStride: Int = 1): List<Bushing> {
        val sizeChanged = width / 2 != halfWidth || height / 2 != halfHeight
        runs++
        // The full search is the expensive part, so most runs only confirm the
        // bushings of the previous frame. A full search still runs regularly to
        // pick up bushings that have come into view.
        val track = previous.isNotEmpty() && !sizeChanged && runs % FULL_SEARCH_EVERY != 0
        frame = gray
        frameWidth = width
        frameStride = pixelStride
        allocate(width / 2, height / 2)
        lastPrepareMs = 0f
        lastSeedMs = 0f
        lastFitMs = 0f

        var bushings = if (track) trackPrevious() else null
        lastRun = if (bushings != null) "tracked" else if (track) "lost, searched" else "searched"
        if (bushings == null) bushings = search()
        previous = bushings
        return bushings
    }

    private fun msSince(start: Long) = (System.nanoTime() - start) / 1e6f

    /** Look for each bushing of the previous frame where it was. Null if any of them is gone. */
    private fun trackPrevious(): List<Bushing>? {
        val bushings = ArrayList<Bushing>(previous.size)
        for (old in previous) {
            val limit = (old.face.r / 2 * TRACK_MARGIN).toInt() + 3
            val cx = (old.face.cx - 0.5f) / 2
            val cy = (old.face.cy - 0.5f) / 2
            // Only the part of the frame around the bushing is needed.
            var start = System.nanoTime()
            val reach = limit + TRACK_SHIFT + 2
            prepareRegion(
                (cx - reach).toInt(), (cy - reach).toInt(), (cx + reach).toInt() + 2, (cy + reach).toInt() + 2,
            )
            lastPrepareMs += msSince(start)
            start = System.nanoTime()
            val found = fitAt(cx, cy, limit, TRACK_SHIFT.toFloat())
            lastFitMs += msSince(start)
            bushings += found ?: return null
        }
        bushings.sortWith(compareBy({ it.face.cx }, { it.face.cy }))
        return bushings
    }

    /**
     * Fit a bushing around a centre given in half-resolution pixels.
     * @param limit how far out to look, in half-resolution pixels.
     * @param maxShift give up when the face centre is further than this from (cx, cy).
     */
    private fun fitAt(cx: Float, cy: Float, limit: Int, maxShift: Float = Float.MAX_VALUE): Bushing? {
        var gradient = RadialGradient(cx, cy, limit)
        var radius = gradient.matchPattern()
        if (radius == 0) return null
        gradient.complete()

        // The centre can be a few pixels off, which smears the profile.
        // Look again from the centre of the face circle.
        val first = gradient.refine(radius.toFloat(), -1, REFINE_WINDOW)
        if (first != null && hypot(first.cx - cx, first.cy - cy) > RECENTER_DISTANCE) {
            if (hypot(first.cx - cx, first.cy - cy) > maxShift) return null
            gradient = RadialGradient(first.cx, first.cy, limit)
            radius = gradient.matchPattern()
            if (radius == 0) return null
            gradient.complete()
        }

        val face = gradient.refine(radius.toFloat(), -1, REFINE_WINDOW) ?: return null
        val gap = gradient.refine(radius * GAP_RATIO, +1, GAP_WINDOW)
        val bore = gradient.refine(radius / FACE_RATIO, +1, REFINE_WINDOW)
        // The face alone is not enough to call it a bushing.
        if (gap == null && bore == null) return null

        // Outline of the plastic: the white -> dark edge further out. It has
        // notches and is not centred on the face, hence the looser fit.
        val ring = gradient.fitEdge(
            (face.r * RING_SEARCH_FROM).toInt(), (face.r * RING_SEARCH_TO).toInt(), -1,
            RING_MIN_INLIER_RATIO, rounds = 4, pointTolerance = RING_POINT_TOLERANCE,
        ) ?: return null // both circles are needed
        // Seen at too much of an angle.
        if (hypot(ring.cx - face.cx, ring.cy - face.cy) > MAX_CENTER_OFFSET * face.r) return null
        // Cut off by the edge of the frame.
        if (ring.cx - ring.r < 0 || ring.cy - ring.r < 0 ||
            ring.cx + ring.r > halfWidth - 1 || ring.cy + ring.r > halfHeight - 1
        ) {
            return null
        }
        return Bushing(toFrame(face), toFrame(ring), gradient.score)
    }

    /** Search the whole frame. */
    private fun search(): List<Bushing> {
        var start = System.nanoTime()
        prepareRegion(0, 0, halfWidth, halfHeight)
        lastPrepareMs += msSince(start)
        start = System.nanoTime()
        prepareSeedImage()
        val seeds = seedCenters()
        lastSeedMs += msSince(start)
        start = System.nanoTime()
        val found = ArrayList<Bushing>()
        for (seed in seeds) {
            found += fitAt(seed[0], seed[1], SEED_FIT_RADIUS) ?: continue
        }
        lastFitMs += msSince(start)

        // Several seeds can land on the same bushing; keep the strongest match.
        found.sortByDescending { it.score }
        val bushings = ArrayList<Bushing>()
        for (candidate in found) {
            val overlaps = bushings.any {
                hypot(candidate.face.cx - it.face.cx, candidate.face.cy - it.face.cy) <
                    candidate.face.r + it.face.r
            }
            if (!overlaps) bushings += candidate
        }
        bushings.sortWith(compareBy({ it.face.cx }, { it.face.cy }))
        return bushings
    }

    private fun allocate(w: Int, h: Int) {
        if (w != halfWidth || h != halfHeight) {
            halfWidth = w
            halfHeight = h
            half = FloatArray(w * h)
            blurred = FloatArray(w * h)
            val quarterSize = (w / 2) * (h / 2)
            quarter = FloatArray(quarterSize)
            seedImage = FloatArray(quarterSize)
            gradientX = FloatArray(quarterSize)
            gradientY = FloatArray(quarterSize)
            votes = IntArray(quarterSize)
            smoothVotes = IntArray(quarterSize)
        }
    }

    /**
     * Fill [half] and [blurred] for a rectangle of the half-resolution image
     * (end exclusive; clipped to the image). Outside it they keep older data.
     */
    private fun prepareRegion(left: Int, top: Int, right: Int, bottom: Int) {
        val w = halfWidth
        val h = halfHeight
        val x0 = max(left, 0)
        val y0 = max(top, 0)
        val x1 = min(right, w)
        val y1 = min(bottom, h)
        if (x0 >= x1 || y0 >= y1) return
        val gray = frame
        val stride = frameStride
        // One pixel more on every side, for the blur.
        val hx0 = max(x0 - 1, 0)
        val hx1 = min(x1 + 1, w)
        for (y in max(y0 - 1, 0) until min(y1 + 1, h)) {
            var upper = (2 * y * frameWidth + 2 * hx0) * stride
            var lower = upper + frameWidth * stride
            val row = y * w
            for (x in hx0 until hx1) {
                val sum = (gray[upper].toInt() and 0xFF) + (gray[upper + stride].toInt() and 0xFF) +
                    (gray[lower].toInt() and 0xFF) + (gray[lower + stride].toInt() and 0xFF)
                half[row + x] = sum * 0.25f
                upper += 2 * stride
                lower += 2 * stride
            }
        }
        // 3x3 box blur. The one-pixel border of the image keeps the unblurred values.
        for (y in y0 until y1) {
            val row = y * w
            if (y == 0 || y == h - 1) {
                for (x in x0 until x1) blurred[row + x] = half[row + x]
                continue
            }
            for (x in x0 until x1) {
                val i = row + x
                blurred[i] = if (x == 0 || x == w - 1) {
                    half[i]
                } else {
                    (
                        half[i - w - 1] + half[i - w] + half[i - w + 1] +
                            half[i - 1] + half[i] + half[i + 1] +
                            half[i + w - 1] + half[i + w] + half[i + w + 1]
                        ) / 9f
                }
            }
        }
    }

    /** The quarter-resolution image the seed search works on. */
    private fun prepareSeedImage() {
        val w = halfWidth
        val qw = w / 2
        val qh = halfHeight / 2
        for (y in 0 until qh) {
            for (x in 0 until qw) {
                val i = 2 * y * w + 2 * x
                quarter[y * qw + x] = (half[i] + half[i + 1] + half[i + w] + half[i + w + 1]) * 0.25f
            }
        }
        // 3x3 Gaussian (1 2 1), like the PC version. A box blur moves the vote peaks.
        System.arraycopy(quarter, 0, seedImage, 0, qw * qh)
        for (y in 1 until qh - 1) {
            for (x in 1 until qw - 1) {
                val i = y * qw + x
                seedImage[i] = (
                    quarter[i - qw - 1] + 2 * quarter[i - qw] + quarter[i - qw + 1] +
                        2 * quarter[i - 1] + 4 * quarter[i] + 2 * quarter[i + 1] +
                        quarter[i + qw - 1] + 2 * quarter[i + qw] + quarter[i + qw + 1]
                    ) / 16f
            }
        }
    }

    /**
     * Likely circle centres in half-resolution pixels, best first.
     *
     * Every edge pixel of the quarter-size image votes along its gradient
     * direction, at all radii, for where a circle centre could be.
     */
    private fun seedCenters(): List<FloatArray> {
        val qw = halfWidth / 2
        val qh = halfHeight / 2

        // Sobel gradient and a histogram of its magnitude.
        histogram.fill(0)
        for (y in 1 until qh - 1) {
            for (x in 1 until qw - 1) {
                val i = y * qw + x
                val gx = seedImage[i - qw + 1] + 2 * seedImage[i + 1] + seedImage[i + qw + 1] -
                    seedImage[i - qw - 1] - 2 * seedImage[i - 1] - seedImage[i + qw - 1]
                val gy = seedImage[i + qw - 1] + 2 * seedImage[i + qw] + seedImage[i + qw + 1] -
                    seedImage[i - qw - 1] - 2 * seedImage[i - qw] - seedImage[i - qw + 1]
                gradientX[i] = gx
                gradientY[i] = gy
                histogram[min(hypot(gx, gy).toInt(), HISTOGRAM_BINS - 1)]++
            }
        }

        // Only the strongest pixels vote: at most SEED_EDGE_SHARE of the image.
        var allowed = (SEED_EDGE_SHARE * qw * qh).toInt()
        var threshold = HISTOGRAM_BINS
        while (threshold > SEED_MIN_GRADIENT && histogram[threshold - 1] <= allowed) {
            threshold--
            allowed -= histogram[threshold]
        }

        votes.fill(0)
        var voters = 0
        for (y in 1 until qh - 1) {
            for (x in 1 until qw - 1) {
                val i = y * qw + x
                val gx = gradientX[i]
                val gy = gradientY[i]
                val magnitude = hypot(gx, gy)
                if (magnitude < threshold) continue
                voters++
                val ux = gx / magnitude
                val uy = gy / magnitude
                var radius = SEED_MIN_RADIUS
                while (radius <= SEED_MAX_RADIUS) {
                    // The centre can be on either side of an edge.
                    vote((x + radius * ux).roundToInt(), (y + radius * uy).roundToInt(), qw, qh)
                    vote((x - radius * ux).roundToInt(), (y - radius * uy).roundToInt(), qw, qh)
                    radius += SEED_RADIUS_STEP
                }
            }
        }
        if (voters == 0) return emptyList()

        // 3x3 sum, so a peak split over neighbouring pixels still counts as one.
        smoothVotes.fill(0)
        for (y in 1 until qh - 1) {
            for (x in 1 until qw - 1) {
                val i = y * qw + x
                smoothVotes[i] = votes[i - qw - 1] + votes[i - qw] + votes[i - qw + 1] +
                    votes[i - 1] + votes[i] + votes[i + 1] +
                    votes[i + qw - 1] + votes[i + qw] + votes[i + qw + 1]
            }
        }

        val centers = ArrayList<FloatArray>()
        var best = 0
        while (centers.size < MAX_SEEDS) {
            var peak = 0
            var peakIndex = -1
            for (i in smoothVotes.indices) {
                if (smoothVotes[i] > peak) {
                    peak = smoothVotes[i]
                    peakIndex = i
                }
            }
            if (centers.isEmpty()) best = peak
            if (peakIndex < 0 || peak < SEED_MIN_SHARE * best) break
            val px = peakIndex % qw
            val py = peakIndex / qw

            // A parabola through the peak and its two neighbours, per axis, gives a
            // centre finer than one seed pixel. A wider average would be pulled
            // towards a neighbouring peak.
            var fx = px.toFloat()
            var fy = py.toFloat()
            if (px in 1 until qw - 1) {
                fx += parabolaShift(smoothVotes[peakIndex - 1], peak, smoothVotes[peakIndex + 1])
            }
            if (py in 1 until qh - 1) {
                fy += parabolaShift(smoothVotes[peakIndex - qw], peak, smoothVotes[peakIndex + qw])
            }
            // Quarter-resolution pixel centres map to half resolution as 2 * q + 0.5.
            centers += floatArrayOf(2 * fx + 0.5f, 2 * fy + 0.5f)

            // Clear the peak so the next strongest one is found.
            for (y in max(py - SEED_SPACING, 0)..min(py + SEED_SPACING, qh - 1)) {
                for (x in max(px - SEED_SPACING, 0)..min(px + SEED_SPACING, qw - 1)) {
                    val dx = x - px
                    val dy = y - py
                    if (dx * dx + dy * dy <= SEED_SPACING * SEED_SPACING) smoothVotes[y * qw + x] = 0
                }
            }
        }
        return centers
    }

    /** Offset of the top of a parabola through three neighbouring values, in -0.5..0.5. */
    private fun parabolaShift(before: Int, peak: Int, after: Int): Float {
        val curve = before - 2 * peak + after
        return if (curve < 0) (0.5f * (before - after) / curve).coerceIn(-0.5f, 0.5f) else 0f
    }

    private fun vote(x: Int, y: Int, width: Int, height: Int) {
        if (x < 0 || y < 0 || x >= width || y >= height) return
        votes[y * width + x]++
    }

    /** Brightness change along the radius around one centre (half-resolution pixels). */
    private inner class RadialGradient(private val cx: Float, private val cy: Float, limit: Int) {
        private val radii = max(
            min(
                min(max(cx, halfWidth - cx), max(cy, halfHeight - cy)).toInt(),
                min(limit, MAX_RADIUS),
            ),
            2,
        )

        // gradient[angle * radii + r] = polar(r + 1) - polar(r - 1). The arrays are shared
        // with the detector to avoid allocating per candidate, so only the most recently
        // created RadialGradient is valid.
        private val gradient = gradientBuffer
        private val profile = profileBuffer
        var score = 0f
            private set

        private var complete = false

        init {
            // The profile only needs every few rays. Most candidates are rejected
            // on the profile alone, so the other rays are sampled later.
            sampleRays(0)
            val count = ANGLES / PROFILE_ANGLE_STEP
            for (r in 0 until radii) {
                for (i in 0 until count) column[i] = gradient[i * PROFILE_ANGLE_STEP * radii + r]
                column.sort(0, count)
                profile[r] = (column[count / 2 - 1] + column[count / 2]) / 2
            }
        }

        /** Sample the rays the profile did not need. Call before [refine] or [fitEdge]. */
        fun complete() {
            if (complete) return
            for (first in 1 until PROFILE_ANGLE_STEP) sampleRays(first)
            complete = true
        }

        private fun sampleRays(first: Int) {
            val polar = polarBuffer
            var angle = first
            while (angle < ANGLES) {
                val dx = cosines[angle]
                val dy = sines[angle]
                for (r in 0 until radii) polar[r] = sample(cx + r * dx, cy + r * dy)
                val row = angle * radii
                gradient[row] = 0f
                gradient[row + radii - 1] = 0f
                for (r in 1 until radii - 1) gradient[row + r] = polar[r + 1] - polar[r - 1]
                angle += PROFILE_ANGLE_STEP
            }
        }

        /** Bilinear sample of the blurred image; outside the image the edge value repeats. */
        private fun sample(x: Float, y: Float): Float {
            val fx = x.coerceIn(0f, halfWidth - 1.001f)
            val fy = y.coerceIn(0f, halfHeight - 1.001f)
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val ax = fx - x0
            val ay = fy - y0
            val i = y0 * halfWidth + x0
            val upper = blurred[i] + (blurred[i + 1] - blurred[i]) * ax
            val lower = blurred[i + halfWidth] + (blurred[i + halfWidth + 1] - blurred[i + halfWidth]) * ax
            return upper + (lower - upper) * ay
        }

        /**
         * Find the face radius that has the other edges of a bushing around it.
         *
         * The face edge goes bright -> dark outwards; the gap, bore and boss
         * edges go dark -> bright. The face needs support from the gap edge,
         * or from the bore and boss edges together. Returns 0 when nothing matches.
         */
        fun matchPattern(): Int {
            var best = 0
            score = 0f
            val last = (radii / (GAP_RATIO * (1 + GAP_TOLERANCE))).toInt() - 1
            for (radius in MIN_FACE_RADIUS until last) {
                val face = -profile[radius]
                if (face < MIN_EDGE_STRENGTH) continue
                val gap = strongest(radius * GAP_RATIO, GAP_TOLERANCE)
                val bore = strongest(radius / FACE_RATIO, RATIO_TOLERANCE)
                val boss = strongest(radius * BOSS_RATIO / FACE_RATIO, RATIO_TOLERANCE)
                val inner = if (bore > 0f && boss > 0f) bore + boss else 0f
                if (gap == 0f && inner == 0f) continue
                if (face + gap + inner > score) {
                    score = face + gap + inner
                    best = radius
                }
            }
            return best
        }

        /** Strongest dark -> bright edge near the radius, or 0 if there is none. */
        private fun strongest(center: Float, tolerance: Float): Float {
            val low = (center * (1 - tolerance)).toInt()
            val high = min((center * (1 + tolerance)).toInt() + 1, radii)
            var best = 0f
            for (r in low until high) best = max(best, profile[r])
            return if (best >= MIN_EDGE_STRENGTH) best else 0f
        }

        /**
         * Take the strongest edge on every ray near the radius and fit a circle.
         * The result is in half-resolution pixels.
         */
        fun refine(radius: Float, sign: Int, window: Float): Circle? = fitEdge(
            (radius * (1 - window)).toInt(), (radius * (1 + window)).toInt() + 1, sign,
            MIN_INLIER_RATIO, rounds = 2,
        )

        /**
         * Fit a circle to the strongest edge found on every ray between two radii.
         * The circle gets its own centre, so it does not have to be concentric
         * with the point the rays start from. The result is in half-resolution pixels.
         */
        fun fitEdge(
            from: Int, to: Int, sign: Int, minInlierRatio: Float, rounds: Int,
            pointTolerance: Float = POINT_TOLERANCE,
        ): Circle? {
            val low = max(from, 1)
            val high = min(to, radii - 1)
            if (high <= low) return null

            val xs = FloatArray(ANGLES)
            val ys = FloatArray(ANGLES)
            val keep = BooleanArray(ANGLES)
            var kept = 0
            for (angle in 0 until ANGLES) {
                val row = angle * radii
                // Only local peaks count. Without this the slope of a stronger
                // neighbouring edge wins at the end of the window.
                var peak = -1
                var peakValue = MIN_EDGE_STRENGTH
                for (r in low until high) {
                    val value = sign * gradient[row + r]
                    if (value >= peakValue &&
                        value >= sign * gradient[row + r - 1] &&
                        value >= sign * gradient[row + r + 1]
                    ) {
                        peak = r
                        peakValue = value
                    }
                }
                if (peak < 0) continue
                // Parabola through the peak and its neighbours gives a sub-pixel radius.
                val before = sign * gradient[row + peak - 1]
                val after = sign * gradient[row + peak + 1]
                val curve = before - 2 * peakValue + after
                val shift = if (curve < 0f) (0.5f * (before - after) / curve).coerceIn(-0.5f, 0.5f) else 0f
                xs[angle] = cx + (peak + shift) * cosines[angle]
                ys[angle] = cy + (peak + shift) * sines[angle]
                keep[angle] = true
                kept++
            }

            var fit: FloatArray? = null
            repeat(rounds) { // fit, drop the points that are off the circle, fit again
                if (kept < ANGLES * minInlierRatio) return null
                val circle = fitCircle(xs, ys, keep) ?: return null
                fit = circle
                val tolerance = max(INLIER_TOLERANCE, pointTolerance * circle[2])
                for (angle in 0 until ANGLES) {
                    if (!keep[angle]) continue
                    val residual = abs(hypot(xs[angle] - circle[0], ys[angle] - circle[1]) - circle[2])
                    if (residual >= tolerance) {
                        keep[angle] = false
                        kept--
                    }
                }
            }
            if (kept < ANGLES * minInlierRatio) return null
            val circle = fit ?: return null
            return Circle(circle[0], circle[1], circle[2], kept.toFloat() / ANGLES)
        }
    }

    /** Half-resolution pixel i covers frame pixels 2i and 2i + 1. */
    private fun toFrame(c: Circle) = Circle(2 * c.cx + 0.5f, 2 * c.cy + 0.5f, 2 * c.r, c.quality)

    /** Least-squares circle through the kept points: (cx, cy, r), or null if degenerate. */
    private fun fitCircle(xs: FloatArray, ys: FloatArray, keep: BooleanArray): FloatArray? {
        var n = 0
        var meanX = 0.0
        var meanY = 0.0
        for (i in xs.indices) {
            if (!keep[i]) continue
            n++
            meanX += xs[i]
            meanY += ys[i]
        }
        if (n < 3) return null
        meanX /= n
        meanY /= n

        // Solve for the centre relative to the mean point (Kasa fit).
        var suu = 0.0
        var suv = 0.0
        var svv = 0.0
        var suuu = 0.0
        var svvv = 0.0
        var suvv = 0.0
        var svuu = 0.0
        for (i in xs.indices) {
            if (!keep[i]) continue
            val u = xs[i] - meanX
            val v = ys[i] - meanY
            suu += u * u
            suv += u * v
            svv += v * v
            suuu += u * u * u
            svvv += v * v * v
            suvv += u * v * v
            svuu += v * u * u
        }
        val det = suu * svv - suv * suv
        if (abs(det) < 1e-9) return null
        val a = 0.5 * (suuu + suvv)
        val b = 0.5 * (svvv + svuu)
        val uc = (a * svv - b * suv) / det
        val vc = (b * suu - a * suv) / det
        val radius = sqrt(uc * uc + vc * vc + (suu + svv) / n)
        return floatArrayOf((meanX + uc).toFloat(), (meanY + vc).toFloat(), radius.toFloat())
    }

    companion object {
        // Known sizes. The face (the ROI) is 5 mm across, the outline of the white
        // plastic ring 8 mm.
        const val FACE_DIAMETER_MM = 5.0f
        const val RING_DIAMETER_MM = 8.0f

        // Radii relative to the bore, measured on captures.
        private const val BOSS_RATIO = 1.36f
        private const val FACE_RATIO = 2.36f
        private const val RATIO_TOLERANCE = 0.04f

        // Where the plastic starts, relative to the face: 1.12 seen from far, 1.14 from near.
        private const val GAP_RATIO = 1.13f
        private const val GAP_TOLERANCE = 0.045f

        // The outline of the plastic ring is looked for between these multiples of
        // the face radius (it was at 1.85 - 2.03 in the far view). It is not a full
        // circle (three notches), so fewer rays have to agree.
        private const val RING_SEARCH_FROM = 1.4f
        private const val RING_SEARCH_TO = 2.4f
        private const val RING_MIN_INLIER_RATIO = 0.4f
        private const val RING_POINT_TOLERANCE = 0.035f // nor exactly round; share of its radius

        // Largest distance between the centres of the face and the ring outline, as
        // a share of the face radius. Seen from straight above it is about 0.1 (the
        // ring is higher than the face); seen at an angle it grows, and then the
        // bushing is not reported.
        private const val MAX_CENTER_OFFSET = 0.2f


        // Seed search: edge pixels of the quarter-resolution image vote for circle centres.
        private const val HISTOGRAM_BINS = 1024
        private const val SEED_MIN_GRADIENT = 12 // Sobel magnitude; weaker pixels do not vote
        private const val SEED_EDGE_SHARE = 0.06f // at most this share of the pixels votes
        private const val SEED_MIN_RADIUS = 5 // quarter-resolution px
        private const val SEED_MAX_RADIUS = 135
        private const val SEED_RADIUS_STEP = 2
        private const val SEED_MIN_SHARE = 0.25f // a peak must reach this share of the best peak

        // Quarter-resolution px between two peaks. Small on purpose: the plastic ring
        // sits higher than the metal face, so from the side their centres are a few
        // pixels apart and both must stay candidates.
        private const val SEED_SPACING = 3
        private const val MAX_SEEDS = 12

        // Everything below is in half-resolution pixels.
        private const val ANGLES = 360
        private const val MAX_RADIUS = 540
        private const val MIN_EDGE_STRENGTH = 4.0f // gray levels
        private const val MIN_FACE_RADIUS = 20
        private const val REFINE_WINDOW = 0.10f
        private const val GAP_WINDOW = 0.06f // narrower: stay between the face and the plastic
        private const val INLIER_TOLERANCE = 1.0f
        private const val POINT_TOLERANCE = 0.02f // share of the radius; the larger of the two counts
        private const val MIN_INLIER_RATIO = 0.5f
        private const val RECENTER_DISTANCE = 1.0f

        // Tracking: look far enough beyond the face radius to see the ring outline,
        // and search the whole frame on every Nth run.
        private const val TRACK_MARGIN = RING_SEARCH_TO + 0.1f
        private const val FULL_SEARCH_EVERY = 20

        // Tracking only prepares the frame around each bushing, with room for the
        // centre to have moved this far (half-resolution px). Further than that
        // counts as lost, and the whole frame is searched.
        private const val TRACK_SHIFT = 6

        // The radial profile is the median over every 4th ray.
        private const val PROFILE_ANGLE_STEP = 4

        // How far out a candidate from the seed search is examined. A face of up to
        // 160 half px (two thirds of the frame height across) still shows its ring.
        private const val SEED_FIT_RADIUS = 400
    }
}

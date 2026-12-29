package com.microlens.viewer

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

/**
 * Runs the bushing detector on camera frames, off the camera and UI threads.
 *
 * The video itself is not touched: it keeps going straight to the screen at
 * full rate. Only the detection result is produced here, a few times per
 * second, and the screens draw it on top of the video. Frames that arrive
 * while a detection is running, or too soon after the last one, are skipped.
 */
class FrameProcessor(private val listener: Listener) : Camera.FrameListener {

    fun interface Listener {
        /** Called on the main thread with the bushings found in the latest frame. */
        fun onBushings(bushings: List<Bushing>)
    }

    private val thread = HandlerThread("MicroLensProcessing").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val detector = BushingDetector()
    private val busy = AtomicBoolean(false)
    private var yuy2 = ByteArray(0)
    private var sizeReported = false
    private var lastStart = 0L
    private var lastLog = 0L

    /** The last run found nothing. Then every run is a search of the whole frame. */
    @Volatile
    private var idle = false

    @Volatile
    private var enabled = true

    /** Camera thread. Copies the frame and hands it to the worker. */
    override fun onFrame(frame: ByteBuffer, width: Int, height: Int) {
        val bytes = width * height * BYTES_PER_PIXEL
        if (!enabled) return
        if (frame.remaining() < bytes) {
            if (!sizeReported) Log.w(TAG, "unexpected frame size ${frame.remaining()} for ${width}x$height")
            sizeReported = true
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastStart < (if (idle) IDLE_INTERVAL_MS else MIN_INTERVAL_MS)) return
        if (!busy.compareAndSet(false, true)) return
        lastStart = now

        // The worker is idle here (busy was false), so the buffer is free to reuse.
        if (yuy2.size != bytes) yuy2 = ByteArray(bytes)
        frame.get(yuy2, 0, bytes)
        worker.post {
            try {
                val bushings = detector.detect(yuy2, width, height, BYTES_PER_PIXEL)
                idle = bushings.isEmpty()
                val took = SystemClock.elapsedRealtime() - now
                if (now - lastLog >= LOG_INTERVAL_MS) {
                    lastLog = now
                    Log.i(
                        TAG,
                        "detect %d ms (%s; prepare %.1f, seeds %.1f, fit %.1f): %s".format(
                            took, detector.lastRun, detector.lastPrepareMs, detector.lastSeedMs,
                            detector.lastFitMs, describe(bushings),
                        ),
                    )
                }
                main.post { if (enabled) listener.onBushings(bushings) }
            } finally {
                busy.set(false)
            }
        }
    }

    /** Stop delivering results. Results already on their way are dropped. */
    fun setEnabled(on: Boolean) {
        enabled = on
        if (on) idle = false // look right away
    }

    fun release() {
        enabled = false
        thread.quitSafely()
    }

    private fun describe(bushings: List<Bushing>): String =
        if (bushings.isEmpty()) {
            "no bushing"
        } else {
            bushings.joinToString("; ") {
                "(%.0f, %.0f) face %.1f px, %.1f um/px, ring %.1f px, %.1f um/px, off %.2f".format(
                    it.face.cx, it.face.cy, 2 * it.face.r, it.mmPerPx * 1000,
                    2 * it.ring.r, it.ringMmPerPx * 1000,
                    hypot(it.ring.cx - it.face.cx, it.ring.cy - it.face.cy) / it.face.r,
                )
            }
        }

    private companion object {
        const val TAG = "MicroLensProcessing"

        // At most 4 detections per second; the jig does not move fast. Confirming the
        // bushings of the previous frame takes about 10 ms on the Note 9.
        const val MIN_INTERVAL_MS = 250L

        // While no bushing is in view every run searches the whole frame, which
        // takes 100 - 300 ms. So look less often.
        const val IDLE_INTERVAL_MS = 1000L
        const val LOG_INTERVAL_MS = 2000L

        // YUY2: luma, chroma, luma, chroma, ...
        const val BYTES_PER_PIXEL = 2
    }
}

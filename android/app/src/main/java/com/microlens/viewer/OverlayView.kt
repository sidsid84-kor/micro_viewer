package com.microlens.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import kotlin.math.min

/**
 * Transparent layer over the video that shows the detected bushings: the
 * ROI circle and the ring outline of each one, its number, and a table row
 * with its sizes.
 *
 * It fills the same parent as the video view and works out by itself where
 * the video sits inside it (centred, aspect ratio kept).
 */
class OverlayView(context: Context) : View(context) {

    private var bushings: List<Bushing> = emptyList()
    private var videoWidth = 16
    private var videoHeight = 9

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
    }

    fun setVideoSize(width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
        invalidate()
    }

    fun setBushings(found: List<Bushing>) {
        if (found.isEmpty() && bushings.isEmpty()) return
        bushings = found
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (bushings.isEmpty()) return

        // Where the video is drawn inside this view.
        val scale = min(width.toFloat() / videoWidth, height.toFloat() / videoHeight)
        val left = (width - videoWidth * scale) / 2
        val top = (height - videoHeight * scale) / 2

        val textSize = height / 42f
        text.textSize = textSize
        outline.textSize = textSize
        outline.strokeWidth = textSize / 6
        stroke.strokeWidth = textSize / 9

        bushings.forEachIndexed { index, bushing ->
            val number = index + 1
            // The ROI stands out; the supporting circles are thinner.
            fun draw(circle: Circle?, color: Int, width: Float) {
                circle ?: return
                stroke.color = color
                stroke.strokeWidth = width
                canvas.drawCircle(left + circle.cx * scale, top + circle.cy * scale, circle.r * scale, stroke)
            }
            val thin = textSize / 16
            val thick = textSize / 7
            draw(bushing.ring, RING_COLOR, thin)
            draw(bushing.face, FACE_COLOR, thick)

            val face = bushing.face
            val x = left + face.cx * scale
            val y = top + face.cy * scale
            val arm = textSize / 2
            stroke.color = FACE_COLOR
            canvas.drawLine(x - arm, y, x + arm, y, stroke)
            canvas.drawLine(x, y - arm, x, y + arm, stroke)

            // Number sits just outside the face circle, on its upper left.
            label(
                canvas, "#$number", FACE_COLOR,
                left + (face.cx - face.r) * scale - textSize, top + (face.cy - face.r) * scale,
            )

            // One table row per bushing in the top left corner, so rows never overlap.
            // Each part has the colour of the circle it describes.
            val ring = bushing.ring
            val faceText = "#%d  ROI center (%.0f, %.0f) px  d %.1f px = %.0f mm  %.1f um/px   ".format(
                number, face.cx, face.cy, 2 * face.r, BushingDetector.FACE_DIAMETER_MM,
                bushing.mmPerPx * 1000,
            )
            val ringText = "ring d %.1f px = %.0f mm  %.1f um/px".format(
                2 * ring.r, BushingDetector.RING_DIAMETER_MM, bushing.ringMmPerPx * 1000,
            )
            val rowX = left + textSize / 2
            val rowY = top + textSize * 1.3f * number
            label(canvas, faceText, FACE_COLOR, rowX, rowY)
            label(canvas, ringText, RING_COLOR, rowX + text.measureText(faceText), rowY)
        }
    }

    private fun label(canvas: Canvas, value: String, color: Int, x: Float, y: Float) {
        val safeX = x.coerceAtLeast(0f)
        val safeY = y.coerceAtLeast(text.textSize)
        text.color = color
        canvas.drawText(value, safeX, safeY, outline)
        canvas.drawText(value, safeX, safeY, text)
    }

    private companion object {
        // Same colours as the PC viewer.
        val FACE_COLOR = Color.rgb(0, 128, 255)
        val RING_COLOR = Color.WHITE
    }
}

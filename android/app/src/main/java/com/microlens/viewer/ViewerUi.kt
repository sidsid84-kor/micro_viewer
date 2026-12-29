package com.microlens.viewer

import android.content.Context
import android.graphics.Color
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.serenegiant.widget.AspectRatioSurfaceView

/**
 * Views for the phone screen: the video surface, a status line and the
 * camera control panel. Tapping the screen opens or closes the panel;
 * tapping it twice quickly switches the detection on or off.
 *
 * It only displays. The stream is owned by MainActivity, which is told
 * through [Listener] when the video surface appears or goes away.
 *
 * In dark mode (used while an external display shows the video) the phone
 * screen stays black: no video is drawn here, and the control panel closes
 * by itself after a while without touches.
 */
class ViewerUi(context: Context, private val listener: Listener) {

    interface Listener {
        fun onPhoneSurface(surface: Surface?)

        /** The control panel was opened or closed. */
        fun onPanelVisible(visible: Boolean)

        /** The user chose the processed view (true) or the raw view (false). */
        fun onProcessingChanged(enabled: Boolean)
    }

    private val video = AspectRatioSurfaceView(context)
    private val markers = OverlayView(context)
    private val status = TextView(context)
    private val panel = ControlPanel(
        context,
        onClose = { setPanelVisible(false) },
        onInteraction = { restartPanelTimeout() },
        onProcessingChanged = { listener.onProcessingChanged(it) },
    )
    private var darkMode = false
    private var streaming = false
    private val hideStatus = Runnable { status.visibility = View.GONE }
    private val closePanel = Runnable { setPanelVisible(false) }

    val root: FrameLayout = FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        addView(video, fill(Gravity.CENTER))
        addView(markers, fill(Gravity.CENTER))
        addView(
            status,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
    }

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTap()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                onDoubleTap()
                return true
            }
        },
    )

    init {
        status.setTextColor(Color.WHITE)
        status.textSize = 18f
        root.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) view.performClick()
            gestures.onTouchEvent(event)
        }
        panel.view.visibility = View.GONE
        // The panel takes the right half, so the video stays visible next to it.
        root.addView(
            panel.view,
            FrameLayout.LayoutParams(
                context.resources.displayMetrics.widthPixels / 2,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END,
            ),
        )
        video.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) =
                listener.onPhoneSurface(holder.surface)

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) = listener.onPhoneSurface(null)
        })
    }

    /** Draw the detected bushings over the video. An empty list clears them. */
    fun showBushings(bushings: List<Bushing>) = markers.setBushings(bushings)

    fun showStatus(message: String) {
        streaming = false
        markers.setBushings(emptyList())
        status.text = message
        setPanelVisible(false)
        refresh()
    }

    fun showVideo(width: Int, height: Int, controls: List<CameraControl>) {
        streaming = true
        video.setAspectRatio(width, height)
        markers.setVideoSize(width, height)
        panel.setControls(controls)
        status.text = hint()
        refresh()
        flashStatus()
    }

    /** Black phone screen without video (true), or normal video view (false). */
    fun setDarkMode(on: Boolean) {
        darkMode = on
        // Removing the view destroys its surface, so nothing is rendered for the phone screen.
        video.visibility = if (on) View.GONE else View.VISIBLE
        markers.visibility = video.visibility
        if (streaming) status.text = hint()
        refresh()
        flashStatus()
        restartPanelTimeout()
    }

    private fun hint() =
        (if (darkMode) "Showing on the external display\n" else "") +
            "Tap for camera controls\nDouble tap to switch the detection on or off"

    private fun onTap() {
        if (!streaming) return
        setPanelVisible(panel.view.visibility != View.VISIBLE)
    }

    private fun onDoubleTap() {
        if (!streaming) return
        val on = panel.toggleProcessing()
        status.text = if (on) "Detection ON" else "Detection OFF"
        flashStatus()
    }

    private fun setPanelVisible(visible: Boolean) {
        if ((panel.view.visibility == View.VISIBLE) == visible) return
        panel.view.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) status.visibility = View.GONE
        restartPanelTimeout()
        listener.onPanelVisible(visible)
    }

    /** In dark mode an untouched panel closes, so the screen goes back to black. */
    private fun restartPanelTimeout() {
        root.removeCallbacks(closePanel)
        if (darkMode && panel.view.visibility == View.VISIBLE) {
            root.postDelayed(closePanel, PANEL_TIMEOUT_MS)
        }
    }

    private fun refresh() {
        status.removeCallbacks(hideStatus)
        // Problems stay visible. While streaming, the status line is only a short hint.
        status.visibility = if (streaming) View.GONE else View.VISIBLE
    }

    private fun flashStatus() {
        if (!streaming || panel.view.visibility == View.VISIBLE) return
        status.removeCallbacks(hideStatus)
        status.visibility = View.VISIBLE
        status.postDelayed(hideStatus, STATUS_FLASH_MS)
    }

    private fun fill(gravity: Int) = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT,
        gravity,
    )

    private companion object {
        const val STATUS_FLASH_MS = 3000L
        const val PANEL_TIMEOUT_MS = 20000L
    }
}

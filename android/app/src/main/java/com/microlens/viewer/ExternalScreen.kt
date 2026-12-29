package com.microlens.viewer

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.WindowManager
import android.widget.FrameLayout
import com.serenegiant.widget.AspectRatioSurfaceView

/**
 * Full-screen video output on an external display (HDMI).
 *
 * While an external display is connected, a window is opened on it and its
 * surface is offered through [Listener.onExternalSurface]. The phone screen
 * then no longer needs to show the video at all.
 */
class ExternalScreen(private val activity: Activity, private val listener: Listener) {

    interface Listener {
        /** The external display appeared (true) or went away (false). */
        fun onExternalScreen(connected: Boolean)

        /** The surface to draw video on, or null when it is gone. */
        fun onExternalSurface(surface: Surface?)
    }

    private val displayManager =
        activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private var presentation: VideoPresentation? = null
    private var videoWidth = 16
    private var videoHeight = 9

    fun start() {
        displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        update()
    }

    fun stop() {
        displayManager.unregisterDisplayListener(displayListener)
        dismiss()
    }

    fun setVideoSize(width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
        presentation?.setVideoSize(width, height)
    }

    /** Draw the detected bushings over the video. An empty list clears them. */
    fun showBushings(bushings: List<Bushing>) {
        presentation?.markers?.setBushings(bushings)
    }

    private fun update() {
        val display = displayManager
            .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .firstOrNull()
        if (presentation?.display?.displayId == display?.displayId) return

        dismiss()
        if (display == null) return
        Log.i(TAG, "external display: ${display.name} ${display.mode}")
        try {
            presentation = VideoPresentation(activity, display).also {
                it.show()
                it.setVideoSize(videoWidth, videoHeight)
            }
            listener.onExternalScreen(true)
        } catch (e: WindowManager.InvalidDisplayException) {
            // The display was removed between detection and show().
            Log.w(TAG, "external display went away", e)
            presentation = null
        }
    }

    private fun dismiss() {
        val current = presentation ?: return
        presentation = null
        current.dismiss()
        listener.onExternalSurface(null)
        listener.onExternalScreen(false)
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = update()
        override fun onDisplayRemoved(displayId: Int) = update()
        // Samsung keeps the HDMI display but changes who may use it when DeX is
        // dismissed, so a change can make it available (or unavailable) too.
        override fun onDisplayChanged(displayId: Int) = update()
    }

    private inner class VideoPresentation(context: Context, display: Display) :
        Presentation(context, display) {

        private val video = AspectRatioSurfaceView(context)
        val markers = OverlayView(context)

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            fun fill() = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
            val root = FrameLayout(context).apply {
                setBackgroundColor(Color.BLACK)
                addView(video, fill())
                addView(markers, fill())
            }
            setContentView(root)
            video.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) =
                    listener.onExternalSurface(holder.surface)

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}

                override fun surfaceDestroyed(holder: SurfaceHolder) =
                    listener.onExternalSurface(null)
            })
        }

        fun setVideoSize(width: Int, height: Int) {
            video.setAspectRatio(width, height)
            markers.setVideoSize(width, height)
        }
    }

    private companion object {
        const val TAG = "MicroLensExternal"
    }
}

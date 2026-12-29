package com.microlens.viewer

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Surface
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Entry point: connects the camera stream to a screen.
 *
 * The video goes to the external display (HDMI) when one is connected, and to
 * the phone screen otherwise. Only one of them is drawn at a time. While the
 * external display is used, the phone screen is black at minimum brightness
 * to keep the phone cool.
 *
 * There are two views, chosen in the control panel: raw (the video only) and
 * processed (detected bushings drawn over the video).
 */
class MainActivity :
    AppCompatActivity(), Camera.Listener, ExternalScreen.Listener, ViewerUi.Listener {

    private lateinit var ui: ViewerUi
    private lateinit var externalScreen: ExternalScreen
    private val camera = Camera(this)
    private val processor = FrameProcessor { showBushings(it) }

    /** Processed view: bushings are detected and drawn over the video. */
    private var processing = true

    private var phoneSurface: Surface? = null
    private var externalSurface: Surface? = null
    private var externalConnected = false
    private var panelVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ViewerUi(this, this)
        setContentView(ui.root)
        externalScreen = ExternalScreen(this, this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyProcessing()
    }

    override fun onDestroy() {
        processor.release()
        super.onDestroy()
    }

    /** Feed frames to the detector in the processed view; in the raw view only show the video. */
    private fun applyProcessing() {
        processor.setEnabled(processing)
        camera.frameListener = if (processing) processor else null
        if (!processing) showBushings(emptyList())
    }

    private fun showBushings(bushings: List<Bushing>) {
        ui.showBushings(bushings)
        externalScreen.showBushings(bushings)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        WindowCompat.getInsetsController(window, ui.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStart() {
        super.onStart()
        externalScreen.start()
        // On Android 10+ the USB permission for a UVC device is only granted
        // to apps that already hold the CAMERA permission, so ask for it first.
        if (hasCameraPermission()) {
            camera.start()
        } else {
            ui.showStatus("Camera permission is needed to use the microscope")
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA
            )
        }
    }

    override fun onStop() {
        camera.stop()
        externalScreen.stop()
        super.onStop()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CAMERA) return
        if (hasCameraPermission()) {
            camera.start()
        } else {
            ui.showStatus("Camera permission was denied. Allow it in the app settings.")
        }
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    /** The external display wins; the phone screen is the fallback. */
    private fun routeOutput() = camera.setOutput(externalSurface ?: phoneSurface)

    /** Dim the phone screen while the video is elsewhere and the panel is not in use. */
    private fun updatePhoneScreen() {
        val dimmed = externalConnected && !panelVisible
        window.attributes = window.attributes.apply {
            screenBrightness = if (dimmed) {
                MIN_BRIGHTNESS
            } else {
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
    }

    // ExternalScreen.Listener: called on the main thread.

    override fun onExternalScreen(connected: Boolean) {
        externalConnected = connected
        ui.setDarkMode(connected)
        updatePhoneScreen()
    }

    // ViewerUi.Listener: called on the main thread.

    override fun onPhoneSurface(surface: Surface?) {
        phoneSurface = surface
        routeOutput()
    }

    override fun onPanelVisible(visible: Boolean) {
        panelVisible = visible
        updatePhoneScreen()
    }

    override fun onProcessingChanged(enabled: Boolean) {
        processing = enabled
        applyProcessing()
    }

    override fun onExternalSurface(surface: Surface?) {
        externalSurface = surface
        routeOutput()
    }

    // Camera.Listener: may be called from a background thread.

    override fun onStatus(message: String) = runOnUiThread { ui.showStatus(message) }

    override fun onStreamStarted(width: Int, height: Int) = runOnUiThread {
        ui.showVideo(width, height, camera.controls)
        externalScreen.setVideoSize(width, height)
    }

    override fun onStreamStopped() = runOnUiThread {
        ui.showStatus("Camera stopped")
        externalScreen.showBushings(emptyList())
    }

    private companion object {
        const val REQUEST_CAMERA = 1

        // Lowest backlight level. 0 is avoided because some devices treat it as "screen off".
        const val MIN_BRIGHTNESS = 0.01f
    }
}

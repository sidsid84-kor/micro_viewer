package com.microlens.viewer

import android.hardware.usb.UsbDevice
import android.util.Log
import android.view.Surface
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.UVCControl
import java.nio.ByteBuffer

/** One adjustable device control (brightness, exposure, ...). */
class CameraControl(
    val name: String,
    val min: Int,
    val max: Int,
    val default: Int,
    private val getter: () -> Int,
    private val setter: (Int) -> Unit,
    /** Present when the device can also adjust this control by itself. */
    val auto: AutoSwitch? = null,
) {
    class AutoSwitch(private val getter: () -> Boolean, private val setter: (Boolean) -> Unit) {
        var enabled: Boolean
            get() = runCatching(getter).getOrDefault(false)
            set(value) {
                runCatching { setter(value) }.onFailure { Log.w("MicroLensCamera", "auto switch", it) }
            }
    }

    var value: Int
        get() = runCatching(getter).getOrDefault(default)
        set(value) {
            runCatching { setter(value.coerceIn(min, max)) }
                .onFailure { Log.w("MicroLensCamera", "$name rejected $value", it) }
        }
}

/**
 * USB microscope access: device connection, the frame stream and device controls.
 *
 * Frames are decoded by the UVC library and drawn straight onto the output
 * surface. Image processing can also get them through [frameListener].
 * This class has no UI dependency; it reports through [Listener].
 */
class Camera(
    private val listener: Listener,
    private val wantedWidth: Int = 1920,
    private val wantedHeight: Int = 1080,
    private val wantedFps: Int = 30,
) {
    /** All callbacks may arrive on a background thread. */
    interface Listener {
        fun onStatus(message: String)
        fun onStreamStarted(width: Int, height: Int)
        fun onStreamStopped()
    }

    /** Receives frames for image processing. Called on a camera thread. */
    fun interface FrameListener {
        /**
         * @param frame YUY2 data, two bytes per pixel: the luma is every even byte.
         *   Only valid during the call, so copy what is needed.
         */
        fun onFrame(frame: ByteBuffer, width: Int, height: Int)
    }

    private var helper: ICameraHelper? = null
    private var output: Surface? = null
    private var attachedOutput: Surface? = null

    /**
     * Set to receive every frame, or null to stop. While null the frames are
     * only drawn on the output surface, which costs less CPU.
     */
    var frameListener: FrameListener? = null
        set(value) {
            field = value
            attachFrameListener()
        }

    private fun attachFrameListener() {
        val helper = helper ?: return
        if (!helper.isCameraOpened) return
        val listener = frameListener
        if (listener == null) {
            helper.setFrameCallback(null, FRAME_FORMAT)
            return
        }
        val size = helper.previewSize ?: return
        val width = size.width
        val height = size.height
        helper.setFrameCallback(
            { frame -> listener.onFrame(frame, width, height) }, FRAME_FORMAT,
        )
    }

    /** Controls the device reports as adjustable. Filled while the stream is running. */
    var controls: List<CameraControl> = emptyList()
        private set

    /** Start watching for the microscope. Requires the CAMERA permission. */
    fun start() {
        if (helper != null) return
        listener.onStatus("Waiting for the microscope...")
        helper = CameraHelper().also { it.setStateCallback(stateCallback) }
    }

    /** Stop the stream and release the USB device. */
    fun stop() {
        helper?.release()
        helper = null
        attachedOutput = null
        controls = emptyList()
    }

    /** Ask the device which controls it supports, with their ranges and defaults. */
    private fun readControls(uvc: UVCControl): List<CameraControl> {
        val found = ArrayList<CameraControl>()

        fun add(
            name: String,
            supported: () -> Boolean,
            limit: () -> IntArray?,
            getter: () -> Int,
            setter: (Int) -> Unit,
            auto: CameraControl.AutoSwitch? = null,
        ) {
            try {
                if (!supported()) return
                val range = limit() ?: return
                if (range.size < 3 || range[0] >= range[1]) return
                found += CameraControl(name, range[0], range[1], range[2], getter, setter, auto)
                Log.i(TAG, "control: $name ${range[0]}..${range[1]} default ${range[2]}")
            } catch (e: RuntimeException) {
                Log.w(TAG, "control $name is not readable", e)
            }
        }

        add("Brightness", uvc::isBrightnessEnable, uvc::updateBrightnessLimit,
            uvc::getBrightness, uvc::setBrightness)
        add("Contrast", uvc::isContrastEnable, uvc::updateContrastLimit,
            uvc::getContrast, uvc::setContrast)
        add("Hue", uvc::isHueEnable, uvc::updateHueLimit, uvc::getHue, uvc::setHue)
        add("Saturation", uvc::isSaturationEnable, uvc::updateSaturationLimit,
            uvc::getSaturation, uvc::setSaturation)
        add("Sharpness", uvc::isSharpnessEnable, uvc::updateSharpnessLimit,
            uvc::getSharpness, uvc::setSharpness)
        add("Gamma", uvc::isGammaEnable, uvc::updateGammaLimit, uvc::getGamma, uvc::setGamma)
        add("White Balance", uvc::isWhiteBalanceEnable, uvc::updateWhiteBalanceLimit,
            uvc::getWhiteBalance, uvc::setWhiteBalance,
            if (runCatching { uvc.isWhiteBalanceAutoEnable }.getOrDefault(false)) {
                CameraControl.AutoSwitch(uvc::getWhiteBalanceAuto, uvc::setWhiteBalanceAuto)
            } else {
                null
            })
        add("Backlight Compensation", uvc::isBacklightCompEnable, uvc::updateBacklightCompLimit,
            uvc::getBacklightComp, uvc::setBacklightComp)
        add("Gain", uvc::isGainEnable, uvc::updateGainLimit, uvc::getGain, uvc::setGain)
        add(EXPOSURE, uvc::isExposureTimeAbsoluteEnable, uvc::updateExposureTimeAbsoluteLimit,
            uvc::getExposureTimeAbsolute, uvc::setExposureTimeAbsolute,
            if (runCatching { uvc.isAutoExposureModeEnable }.getOrDefault(false)) {
                CameraControl.AutoSwitch(uvc::isExposureTimeAuto, uvc::setExposureTimeAuto)
            } else {
                null
            })
        return found
    }

    /** Set the surface frames are drawn on, or null to detach it. */
    fun setOutput(surface: Surface?) {
        output = surface
        attachOutput()
    }

    private fun attachOutput() {
        val helper = helper ?: return
        if (!helper.isCameraOpened) return
        if (attachedOutput === output) return
        attachedOutput?.let { helper.removeSurface(it) }
        output?.let { helper.addSurface(it, false) }
        attachedOutput = output
    }

    private fun chooseSize(sizes: List<Size>): Size? {
        sizes.forEach { Log.i(TAG, "supported: $it") }
        // MJPEG is the only format that reaches 30 fps at 1080p on this device.
        val mjpeg = sizes.filter { it.type == FRAME_TYPE_MJPEG }.ifEmpty { sizes }
        val chosen = mjpeg.firstOrNull { it.width == wantedWidth && it.height == wantedHeight }
            ?: mjpeg.maxByOrNull { it.width * it.height }
            ?: return null
        return chosen.clone().apply {
            val rates = fpsList.orEmpty()
            fps = when {
                rates.isEmpty() || wantedFps in rates -> wantedFps
                else -> rates.filter { it <= wantedFps }.maxOrNull() ?: rates.minOrNull()!!
            }
        }
    }

    private val stateCallback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) {
            listener.onStatus("Microscope found. Requesting USB access...")
            // Triggers the USB permission dialog when access is not granted yet.
            helper?.selectDevice(device)
        }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            listener.onStatus("Opening camera...")
            helper?.openCamera()
        }

        override fun onCameraOpen(device: UsbDevice) {
            val helper = helper ?: return
            chooseSize(helper.supportedSizeList.orEmpty())?.let {
                Log.i(TAG, "using: $it")
                helper.previewSize = it
            }
            attachFrameListener()
            helper.startPreview()
            attachOutput()
            controls = helper.uvcControl?.let { readControls(it) }.orEmpty()
            val size = helper.previewSize
            listener.onStreamStarted(size?.width ?: wantedWidth, size?.height ?: wantedHeight)
        }

        override fun onCameraClose(device: UsbDevice) {
            attachedOutput?.let { helper?.removeSurface(it) }
            attachedOutput = null
            controls = emptyList()
            listener.onStreamStopped()
        }

        override fun onDeviceClose(device: UsbDevice) {}

        override fun onDetach(device: UsbDevice) {
            listener.onStatus("Microscope disconnected")
        }

        override fun onCancel(device: UsbDevice) {
            listener.onStatus("USB access was denied")
        }

        override fun onError(device: UsbDevice, e: CameraException) {
            Log.e(TAG, "camera error", e)
            listener.onStatus("Camera error: $e")
        }
    }

    companion object {
        /** Name of the exposure control. Its value is an exposure time in units of 0.1 ms. */
        const val EXPOSURE = "Exposure"

        private const val TAG = "MicroLensCamera"

        // Size.type is the UVC frame descriptor subtype: 7 = MJPEG, 5 = uncompressed (YUY2).
        private const val FRAME_TYPE_MJPEG = 7

        // YUY2 is what the library decodes MJPEG into, so asking for it avoids a
        // second conversion of every frame. NV21 cost about half a core more.
        private const val FRAME_FORMAT = UVCCamera.PIXEL_FORMAT_YUV
    }
}

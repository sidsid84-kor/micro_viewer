package com.microlens.viewer

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * Slider panel for the camera controls.
 *
 * The rows are built from whatever the device reports, so nothing here is
 * specific to one microscope model.
 */
class ControlPanel(
    private val context: Context,
    private val onClose: () -> Unit,
    /** Called on every touch of a control, so the owner can keep the panel open. */
    private val onInteraction: () -> Unit,
    /** Called when the user switches between the processed and the raw view. */
    private val onProcessingChanged: (Boolean) -> Unit,
) {
    private val rows = ArrayList<Row>()
    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var processing = true
    private val viewButton: Button = button("") {
        onInteraction()
        toggleProcessing()
    }

    val view: View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.argb(210, 0, 0, 0))
        val pad = dp(12)
        setPadding(pad, pad, pad, pad)
        // Swallow taps so they do not fall through to the video behind the panel.
        isClickable = true

        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("Camera controls", 18f), weighted())
            addView(button("Reset all") { resetAll() })
            addView(button("Close") { onClose() })
        })
        showViewMode()
        addView(viewButton)
        addView(
            ScrollView(context).apply { addView(list) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )
    }

    fun setControls(controls: List<CameraControl>) {
        rows.clear()
        list.removeAllViews()
        if (controls.isEmpty()) {
            list.addView(label("The camera reports no adjustable controls", 14f))
            return
        }
        controls.forEach { rows += Row(it) }
    }

    /** Switch between the processed and the raw view. Returns true for processed. */
    fun toggleProcessing(): Boolean {
        processing = !processing
        showViewMode()
        onProcessingChanged(processing)
        return processing
    }

    /** Processed: detection results are drawn over the video. Raw: the video only. */
    private fun showViewMode() {
        viewButton.text = if (processing) "View: Processed" else "View: Raw"
    }

    private fun resetAll() {
        onInteraction()
        rows.forEach { it.resetToDefault() }
    }

    private inner class Row(private val control: CameraControl) {
        private val valueLabel = label("", 14f)
        private val slider = SeekBar(context)
        private val autoBox = control.auto?.let { CheckBox(context) }
        private var updating = false

        init {
            // Slider positions run from 0, so every position maps to a valid value.
            slider.max = control.max - control.min
            autoBox?.apply {
                text = "Auto"
                setTextColor(Color.WHITE)
            }

            list.addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, 0)
                addView(label(control.name, 15f), weighted())
                addView(valueLabel)
                autoBox?.let { addView(it) }
                addView(button("Default") {
                    onInteraction()
                    resetToDefault()
                })
            })
            list.addView(
                slider,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40)),
            )

            refresh()

            slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (updating || !fromUser) return
                    onInteraction()
                    val value = control.min + progress
                    control.value = value
                    valueLabel.text = format(value)
                }

                override fun onStartTrackingTouch(bar: SeekBar) = onInteraction()
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
            autoBox?.setOnCheckedChangeListener { _, checked ->
                if (updating) return@setOnCheckedChangeListener
                onInteraction()
                control.auto?.enabled = checked
                // Leaving auto: apply the slider value so the device uses what is shown.
                if (!checked) control.value = control.min + slider.progress
                refresh()
            }
        }

        /** Load the current device state into the widgets. */
        fun refresh() {
            updating = true
            val value = control.value
            val auto = control.auto?.enabled ?: false
            slider.progress = (value - control.min).coerceIn(0, slider.max)
            valueLabel.text = format(value)
            autoBox?.isChecked = auto
            slider.isEnabled = !auto
            updating = false
        }

        fun resetToDefault() {
            control.auto?.enabled = false
            control.value = control.default
            refresh()
        }

        private fun format(value: Int): String =
            if (control.name == Camera.EXPOSURE) {
                // The exposure value is a time in units of 0.1 ms.
                "$value (${value / 10.0} ms)  "
            } else {
                "$value  "
            }
    }

    private fun label(text: String, size: Float) = TextView(context).apply {
        this.text = text
        textSize = size
        setTextColor(Color.WHITE)
    }

    private fun button(text: String, onClick: () -> Unit) = Button(context).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun weighted() =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}

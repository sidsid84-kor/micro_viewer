"""Widgets for the microscope viewer.

The window only displays frames and edits camera controls. It does not own
the camera stream: it emits camera_toggled and main.py starts or stops it.
"""

import time
from pathlib import Path

from PySide6.QtCore import Qt, Signal
from PySide6.QtGui import QImage, QPixmap
from PySide6.QtWidgets import (
    QCheckBox,
    QGridLayout,
    QGroupBox,
    QHBoxLayout,
    QLabel,
    QMainWindow,
    QPushButton,
    QSizePolicy,
    QSlider,
    QVBoxLayout,
    QWidget,
)

from camera import CameraControl, CameraError


class ControlRow:
    """One slider row bound to a camera control."""

    def __init__(self, control: CameraControl, grid: QGridLayout, row: int):
        self.control = control

        self.slider = QSlider(Qt.Horizontal)
        # Slider positions are step indexes so every position is a valid value.
        self.slider.setRange(0, (control.maximum - control.minimum) // control.step)
        self.slider.setMinimumWidth(220)
        self.value_label = QLabel()
        self.value_label.setMinimumWidth(90)
        self.auto_box = QCheckBox("Auto") if control.has_auto else None
        self.default_button = QPushButton("Default")

        name_label = QLabel(control.name)
        name_label.setToolTip(
            f"range {control.minimum} .. {control.maximum}, step {control.step}, "
            f"default {control.default}"
        )
        grid.addWidget(name_label, row, 0)
        grid.addWidget(self.slider, row, 1)
        grid.addWidget(self.value_label, row, 2)
        if self.auto_box is not None:
            grid.addWidget(self.auto_box, row, 3)
        grid.addWidget(self.default_button, row, 4)

        self.refresh()

        self.slider.valueChanged.connect(self._on_slider_changed)
        self.default_button.clicked.connect(self.reset_to_default)
        if self.auto_box is not None:
            self.auto_box.toggled.connect(self._on_auto_toggled)

    def _to_position(self, value: int) -> int:
        return (value - self.control.minimum) // self.control.step

    def _to_value(self, position: int) -> int:
        return self.control.minimum + position * self.control.step

    def _format(self, value: int) -> str:
        if self.control.name == "Exposure":
            # DirectShow exposure is log2 of the exposure time in seconds.
            seconds = f"1/{2 ** -value} s" if value < 0 else f"{2 ** value} s"
            return f"{value} ({seconds})"
        return str(value)

    def refresh(self) -> None:
        """Load the current device state into the widgets."""
        try:
            value, is_auto = self.control.get()
        except CameraError:
            value, is_auto = self.control.default, False
        self.slider.blockSignals(True)
        self.slider.setValue(self._to_position(value))
        self.slider.blockSignals(False)
        self.value_label.setText(self._format(value))
        if self.auto_box is not None:
            self.auto_box.blockSignals(True)
            self.auto_box.setChecked(is_auto)
            self.auto_box.blockSignals(False)
        self.slider.setEnabled(not is_auto)

    def _apply(self, value: int, auto: bool) -> None:
        try:
            self.control.set(value, auto)
        except CameraError as error:
            self.value_label.setText("rejected")
            print(error)
            return
        self.value_label.setText(self._format(value))

    def _on_slider_changed(self, position: int) -> None:
        self._apply(self._to_value(position), auto=False)

    def _on_auto_toggled(self, checked: bool) -> None:
        self._apply(self._to_value(self.slider.value()), auto=checked)
        self.refresh()

    def reset_to_default(self) -> None:
        self._apply(self.control.default, auto=False)
        self.refresh()


class MainWindow(QMainWindow):
    # Emitted when the user switches the camera on or off.
    camera_toggled = Signal(bool)
    # Emitted when the user switches between the processed view (True) and the raw view.
    processing_toggled = Signal(bool)

    def __init__(self, controls, capture_dir: Path, controls_error: str = ""):
        super().__init__()
        self.setWindowTitle("micro_lens")
        self._capture_dir = capture_dir
        self._last_image = None

        self.video_label = QLabel("Camera off")
        self.video_label.setAlignment(Qt.AlignCenter)
        self.video_label.setMinimumSize(640, 360)
        self.video_label.setSizePolicy(QSizePolicy.Ignored, QSizePolicy.Ignored)
        self.video_label.setStyleSheet("background-color: black; color: white;")

        self.power_button = QPushButton("Camera: OFF")
        self.power_button.setCheckable(True)
        self.power_button.toggled.connect(self._on_power_toggled)

        self.view_button = QPushButton("View: Processed")
        self.view_button.setCheckable(True)
        self.view_button.setChecked(True)
        self.view_button.setToolTip("Processed: detection results drawn on the video. Raw: the video only.")
        self.view_button.toggled.connect(self._on_view_toggled)

        self.rows = []
        controls_box = QGroupBox("Camera controls")
        grid = QGridLayout(controls_box)
        if controls_error:
            grid.addWidget(QLabel(f"Cannot read camera controls: {controls_error}"), 0, 0)
        for row, control in enumerate(controls):
            self.rows.append(ControlRow(control, grid, row))

        reset_button = QPushButton("Reset all to default")
        reset_button.clicked.connect(self.reset_all)
        snapshot_button = QPushButton("Save snapshot")
        snapshot_button.clicked.connect(self.save_snapshot)

        side = QVBoxLayout()
        side.addWidget(self.power_button)
        side.addWidget(self.view_button)
        side.addWidget(controls_box)
        side.addWidget(reset_button)
        side.addWidget(snapshot_button)
        side.addStretch(1)

        layout = QHBoxLayout()
        layout.addWidget(self.video_label, 1)
        layout.addLayout(side)
        central = QWidget()
        central.setLayout(layout)
        self.setCentralWidget(central)
        self.resize(1500, 760)

    def set_camera_on(self, on: bool) -> None:
        """Switch the camera as if the user pressed the button."""
        self.power_button.setChecked(on)

    def _on_power_toggled(self, on: bool) -> None:
        self.power_button.setText("Camera: ON" if on else "Camera: OFF")
        self.video_label.setPixmap(QPixmap())
        self.video_label.setText("Opening camera..." if on else "Camera off")
        self.camera_toggled.emit(on)

    def _on_view_toggled(self, processed: bool) -> None:
        self.view_button.setText("View: Processed" if processed else "View: Raw")
        self.processing_toggled.emit(processed)

    def show_frame(self, image: QImage) -> None:
        self._last_image = image
        pixmap = QPixmap.fromImage(image).scaled(
            self.video_label.size(), Qt.KeepAspectRatio, Qt.SmoothTransformation
        )
        self.video_label.setPixmap(pixmap)

    def show_error(self, message: str) -> None:
        """Show a stream failure and put the button back to OFF."""
        self.power_button.blockSignals(True)
        self.power_button.setChecked(False)
        self.power_button.blockSignals(False)
        self.power_button.setText("Camera: OFF")
        self.video_label.setPixmap(QPixmap())
        self.video_label.setText(message)
        self.statusBar().showMessage(message)

    def reset_all(self) -> None:
        for row in self.rows:
            row.reset_to_default()

    def save_snapshot(self) -> None:
        if self._last_image is None:
            self.statusBar().showMessage("No frame to save yet", 3000)
            return
        self._capture_dir.mkdir(exist_ok=True)
        path = self._capture_dir / f"capture_{time.strftime('%Y%m%d_%H%M%S')}.png"
        if self._last_image.save(str(path)):
            self.statusBar().showMessage(f"Saved {path}", 5000)
        else:
            self.statusBar().showMessage(f"Failed to save {path}", 5000)

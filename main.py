"""USB microscope viewer: entry point and frame pipeline.

Pipeline: camera.py (capture) -> process_frame() -> ui.py (display).
Image processing goes into process_frame().

Run:
    .venv\\Scripts\\python.exe main.py [--index 0] [--width 1920] [--height 1080] [--fps 30]
"""

import argparse
import sys
from pathlib import Path

import cv2
import numpy as np
from PySide6.QtCore import QObject, QThread, Signal
from PySide6.QtGui import QImage
from PySide6.QtWidgets import QApplication

from camera import CameraError, list_camera_controls, open_capture
from processing import BushingTracker, draw_bushings

_tracker = BushingTracker()
from ui import MainWindow

CAPTURE_DIR = Path(__file__).resolve().parent / "captures"


def process_frame(frame: np.ndarray) -> np.ndarray:
    """Image processing hook, applied to every frame before it is displayed.

    Receives a BGR frame. May return a BGR or a single-channel (grayscale)
    image. Runs in the capture thread, so it does not block the UI.
    """
    return draw_bushings(frame, _tracker.detect(frame))


def to_qimage(frame: np.ndarray) -> QImage:
    conversion = cv2.COLOR_GRAY2RGB if frame.ndim == 2 else cv2.COLOR_BGR2RGB
    rgb = cv2.cvtColor(frame, conversion)
    height, width, _ = rgb.shape
    # copy() detaches the image from the numpy buffer, which is reused.
    return QImage(rgb.data, width, height, 3 * width, QImage.Format_RGB888).copy()


class CaptureWorker(QThread):
    """Reads frames, runs process_frame() on them and hands them to the UI."""

    frame_ready = Signal(QImage)
    failed = Signal(str)

    def __init__(self, index: int, width: int, height: int, fps: int, parent=None):
        super().__init__(parent)
        self._settings = (index, width, height, fps)
        # False shows the camera image as it is. Set from the UI thread; a plain
        # bool is safe to read here without a lock.
        self.processing = True

    def run(self) -> None:
        try:
            cap = open_capture(*self._settings)
        except CameraError as error:
            self.failed.emit(str(error))
            return

        failed_reads = 0
        try:
            while not self.isInterruptionRequested():
                ok, frame = cap.read()
                if not ok:
                    failed_reads += 1
                    if failed_reads > 30:
                        self.failed.emit("Camera stopped delivering frames")
                        return
                    continue
                failed_reads = 0
                if self.processing:
                    frame = process_frame(frame)
                self.frame_ready.emit(to_qimage(frame))
        finally:
            cap.release()


class Viewer(QObject):
    """Connects the camera stream to the window."""

    def __init__(self, index: int, width: int, height: int, fps: int):
        super().__init__()
        self._settings = (index, width, height, fps)
        self._worker = None
        self._processing = True

        try:
            controls, controls_error = list_camera_controls(index), ""
        except CameraError as error:
            controls, controls_error = [], str(error)

        self.window = MainWindow(controls, CAPTURE_DIR, controls_error)
        self.window.camera_toggled.connect(self._on_camera_toggled)
        self.window.processing_toggled.connect(self._on_processing_toggled)

    def _on_processing_toggled(self, on: bool) -> None:
        # Kept here too, so the choice survives switching the camera off and on.
        self._processing = on
        if self._worker is not None:
            self._worker.processing = on

    def start(self) -> None:
        self.window.show()
        self.window.set_camera_on(True)

    def _on_camera_toggled(self, on: bool) -> None:
        if on:
            self._worker = CaptureWorker(*self._settings, self)
            self._worker.processing = self._processing
            self._worker.frame_ready.connect(self.window.show_frame)
            self._worker.failed.connect(self._on_failed)
            self._worker.start()
        else:
            self.stop()

    def _on_failed(self, message: str) -> None:
        self.stop()
        self.window.show_error(message)

    def stop(self) -> None:
        """Stop the stream and release the camera for other apps."""
        if self._worker is None:
            return
        # Disconnect first so frames already queued are not shown after stopping.
        self._worker.frame_ready.disconnect(self.window.show_frame)
        self._worker.failed.disconnect(self._on_failed)
        self._worker.requestInterruption()
        self._worker.wait(3000)
        self._worker = None


def main() -> None:
    parser = argparse.ArgumentParser(description="USB microscope viewer")
    parser.add_argument("--index", type=int, default=0, help="camera index")
    parser.add_argument("--width", type=int, default=1920)
    parser.add_argument("--height", type=int, default=1080)
    parser.add_argument("--fps", type=int, default=30)
    args = parser.parse_args()

    app = QApplication(sys.argv[:1])
    viewer = Viewer(args.index, args.width, args.height, args.fps)
    app.aboutToQuit.connect(viewer.stop)
    viewer.start()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()

"""Camera access for the USB microscope: frame capture and device controls.

Frames are captured with OpenCV (DirectShow backend). The controls are read
from and written to the device through the DirectShow property interfaces
(IAMVideoProcAmp / IAMCameraControl), which report the real range, step and
default of each control.

This module has no UI dependency.
"""

from ctypes import HRESULT, POINTER, byref, c_int, c_long, c_ulong, c_void_p
from dataclasses import dataclass

import comtypes
import cv2
from comtypes import GUID, IUnknown, STDMETHOD


class CameraError(RuntimeError):
    """The camera could not be opened, or it rejected a request."""


# ---------------------------------------------------------------------------
# Frame capture
# ---------------------------------------------------------------------------


def open_capture(index: int, width: int, height: int, fps: int) -> cv2.VideoCapture:
    """Open the camera for streaming. The caller must release() it."""
    cap = cv2.VideoCapture(index, cv2.CAP_DSHOW)
    if not cap.isOpened():
        raise CameraError(f"Cannot open camera index {index}")
    cap.set(cv2.CAP_PROP_FRAME_WIDTH, width)
    cap.set(cv2.CAP_PROP_FRAME_HEIGHT, height)
    cap.set(cv2.CAP_PROP_FPS, fps)
    # MJPG is required for 1080p at 30 fps (YUY2 only gives 5 fps at 1080p).
    # It must be set last: setting size or fps afterwards falls back to YUY2.
    cap.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*"MJPG"))
    return cap


# ---------------------------------------------------------------------------
# DirectShow interfaces
# ---------------------------------------------------------------------------

CLSID_SystemDeviceEnum = GUID("{62BE5D10-60EB-11D0-BD3B-00A0C911CE86}")
CLSID_VideoInputDeviceCategory = GUID("{860BB310-5D01-11D0-BD3B-00A0C911CE86}")
IID_IBaseFilter = GUID("{56A86895-0AD4-11CE-B03A-0020AF0BA770}")

FLAG_AUTO = 0x1
FLAG_MANUAL = 0x2


class IMoniker(IUnknown):
    _iid_ = GUID("{0000000F-0000-0000-C000-000000000046}")
    # Only BindToObject is used; the entries before it keep the vtable layout.
    _methods_ = [
        STDMETHOD(HRESULT, "GetClassID", [c_void_p]),
        STDMETHOD(HRESULT, "IsDirty", []),
        STDMETHOD(HRESULT, "Load", [c_void_p]),
        STDMETHOD(HRESULT, "Save", [c_void_p, c_int]),
        STDMETHOD(HRESULT, "GetSizeMax", [c_void_p]),
        STDMETHOD(
            HRESULT,
            "BindToObject",
            [c_void_p, c_void_p, POINTER(GUID), POINTER(POINTER(IUnknown))],
        ),
    ]


class IEnumMoniker(IUnknown):
    _iid_ = GUID("{00000102-0000-0000-C000-000000000046}")
    _methods_ = [
        STDMETHOD(HRESULT, "Next", [c_ulong, POINTER(POINTER(IMoniker)), POINTER(c_ulong)]),
    ]


class ICreateDevEnum(IUnknown):
    _iid_ = GUID("{29840822-5B84-11D0-BD3B-00A0C911CE86}")
    _methods_ = [
        STDMETHOD(
            HRESULT,
            "CreateClassEnumerator",
            [POINTER(GUID), POINTER(POINTER(IEnumMoniker)), c_ulong],
        ),
    ]


_PROPERTY_METHODS = [
    STDMETHOD(
        HRESULT,
        "GetRange",
        [c_long, POINTER(c_long), POINTER(c_long), POINTER(c_long), POINTER(c_long), POINTER(c_long)],
    ),
    STDMETHOD(HRESULT, "Set", [c_long, c_long, c_long]),
    STDMETHOD(HRESULT, "Get", [c_long, POINTER(c_long), POINTER(c_long)]),
]


class IAMVideoProcAmp(IUnknown):
    _iid_ = GUID("{C6E13360-30AC-11D0-A18C-00A0C9118956}")
    _methods_ = _PROPERTY_METHODS


class IAMCameraControl(IUnknown):
    _iid_ = GUID("{C6E13370-30AC-11D0-A18C-00A0C9118956}")
    _methods_ = _PROPERTY_METHODS


# (display name, property id) in the order defined by DirectShow.
VIDEO_PROC_AMP_PROPERTIES = [
    ("Brightness", 0),
    ("Contrast", 1),
    ("Hue", 2),
    ("Saturation", 3),
    ("Sharpness", 4),
    ("Gamma", 5),
    ("Color Enable", 6),
    ("White Balance", 7),
    ("Backlight Compensation", 8),
    ("Gain", 9),
]
CAMERA_CONTROL_PROPERTIES = [
    ("Pan", 0),
    ("Tilt", 1),
    ("Roll", 2),
    ("Zoom", 3),
    ("Exposure", 4),
    ("Iris", 5),
    ("Focus", 6),
]


def _open_device_filter(index: int):
    """Return the DirectShow capture filter for the given camera index.

    The enumeration order is the same one OpenCV's DirectShow backend uses,
    so the index matches open_capture(index, ...).
    """
    dev_enum = comtypes.CoCreateInstance(
        CLSID_SystemDeviceEnum, ICreateDevEnum, comtypes.CLSCTX_INPROC_SERVER
    )
    monikers = POINTER(IEnumMoniker)()
    dev_enum.CreateClassEnumerator(byref(CLSID_VideoInputDeviceCategory), byref(monikers), 0)
    if not monikers:
        raise CameraError("No video capture devices found")

    current = 0
    while True:
        moniker = POINTER(IMoniker)()
        fetched = c_ulong()
        monikers.Next(1, byref(moniker), byref(fetched))
        if fetched.value == 0:
            break
        if current == index:
            device_filter = POINTER(IUnknown)()
            moniker.BindToObject(None, None, byref(IID_IBaseFilter), byref(device_filter))
            return device_filter
        current += 1
    raise CameraError(f"Camera index {index} not found")


# ---------------------------------------------------------------------------
# Device controls
# ---------------------------------------------------------------------------


@dataclass
class CameraControl:
    """One adjustable device control (brightness, exposure, ...)."""

    name: str
    interface: object
    prop: int
    minimum: int
    maximum: int
    step: int
    default: int
    has_auto: bool

    def get(self):
        """Return (value, is_auto)."""
        value, flags = c_long(), c_long()
        try:
            self.interface.Get(self.prop, byref(value), byref(flags))
        except comtypes.COMError as error:
            raise CameraError(f"{self.name}: cannot read value ({error})") from error
        return value.value, bool(flags.value & FLAG_AUTO)

    def set(self, value: int, auto: bool = False) -> None:
        try:
            self.interface.Set(self.prop, int(value), FLAG_AUTO if auto else FLAG_MANUAL)
        except comtypes.COMError as error:
            raise CameraError(f"{self.name}: device rejected value {value} ({error})") from error


def list_camera_controls(index: int):
    """Return every control the camera reports as adjustable."""
    try:
        device_filter = _open_device_filter(index)
    except comtypes.COMError as error:
        raise CameraError(f"Cannot access camera index {index} ({error})") from error

    controls = []
    for interface_type, properties in (
        (IAMVideoProcAmp, VIDEO_PROC_AMP_PROPERTIES),
        (IAMCameraControl, CAMERA_CONTROL_PROPERTIES),
    ):
        try:
            interface = device_filter.QueryInterface(interface_type)
        except comtypes.COMError:
            continue
        for name, prop in properties:
            lo, hi, step, default, caps = c_long(), c_long(), c_long(), c_long(), c_long()
            try:
                interface.GetRange(
                    prop, byref(lo), byref(hi), byref(step), byref(default), byref(caps)
                )
            except comtypes.COMError:
                continue  # Property not supported by this camera.
            if lo.value >= hi.value:
                continue
            controls.append(
                CameraControl(
                    name=name,
                    interface=interface,
                    prop=prop,
                    minimum=lo.value,
                    maximum=hi.value,
                    step=max(1, step.value),
                    default=default.value,
                    has_auto=bool(caps.value & FLAG_AUTO),
                )
            )
    return controls

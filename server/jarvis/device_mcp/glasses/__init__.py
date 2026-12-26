"""Import each capability once to populate the glasses service."""
from ..registry import DeviceService

service = DeviceService("jarvis_glasses")

from . import voice, display, camera, controls, band  # noqa: E402, F401

"""CPU, RAM, GPU and the name of the active app."""

from __future__ import annotations

import ctypes
import platform
import shutil
import subprocess

import psutil


def gpu_percent() -> float | None:
    """GPU utilisation via nvidia-smi when present; None otherwise (e.g. Apple Silicon)."""
    exe = shutil.which("nvidia-smi")
    if not exe:
        return None
    try:
        out = subprocess.run(
            [exe, "--query-gpu=utilization.gpu", "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=3,
        ).stdout
        vals = [float(x) for x in out.split() if x.strip()]
        return max(vals) if vals else None
    except (OSError, ValueError, subprocess.TimeoutExpired):
        return None


def snapshot() -> dict:
    return {
        "cpu": psutil.cpu_percent(interval=None),
        "ram": psutil.virtual_memory().percent,
        "gpu": gpu_percent(),
    }


def _mac_active_app() -> str | None:
    # lsappinfo needs no extra permissions (unlike AppleScript/System Events).
    try:
        asn = subprocess.run(["lsappinfo", "front"], capture_output=True, text=True, timeout=2).stdout.strip()
        if not asn:
            return None
        out = subprocess.run(["lsappinfo", "info", "-only", "name", asn], capture_output=True, text=True, timeout=2).stdout
        # e.g.  "LSDisplayName"="Visual Studio Code"
        if "=" in out:
            return out.split("=", 1)[1].strip().strip('"') or None
    except (OSError, subprocess.TimeoutExpired):
        pass
    return None


def _windows_active_app() -> str | None:
    try:
        user32 = ctypes.windll.user32  # type: ignore[attr-defined]
        hwnd = user32.GetForegroundWindow()
        pid = ctypes.c_ulong()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        name = psutil.Process(pid.value).name()
        return name[:-4] if name.lower().endswith(".exe") else name
    except Exception:  # noqa: BLE001
        return None


def _linux_active_app() -> str | None:
    if not shutil.which("xdotool"):
        return None
    try:
        pid = subprocess.run(["xdotool", "getactivewindow", "getwindowpid"], capture_output=True, text=True, timeout=2).stdout.strip()
        return psutil.Process(int(pid)).name() if pid.isdigit() else None
    except (OSError, ValueError, psutil.Error, subprocess.TimeoutExpired):
        return None


def active_app(system: str | None = None) -> str | None:
    s = (system or platform.system()).lower()
    if s == "darwin":
        return _mac_active_app()
    if s == "windows":
        return _windows_active_app()
    return _linux_active_app()

"""Deck actions: key combos, media keys, URLs, apps, clipboard, allow-listed shell commands, text."""

from __future__ import annotations

import platform
import shutil
import subprocess
import webbrowser
from typing import Callable, Protocol

MEDIA_KEYS = {"play_pause", "next", "previous", "volume_up", "volume_down", "mute"}

MODIFIERS = {
    "ctrl": "ctrl", "control": "ctrl",
    "shift": "shift",
    "alt": "alt", "option": "alt", "opt": "alt",
    "cmd": "cmd", "command": "cmd", "win": "cmd", "super": "cmd", "meta": "cmd", "gui": "cmd",
}

NAMED_KEYS = {
    "enter": "enter", "return": "enter", "esc": "esc", "escape": "esc", "tab": "tab", "space": "space",
    "backspace": "backspace", "delete": "delete", "del": "delete", "up": "up", "down": "down",
    "left": "left", "right": "right", "home": "home", "end": "end", "pageup": "page_up",
    "pagedown": "page_down", "capslock": "caps_lock", "insert": "insert", "printscreen": "print_screen",
}


class Keyboard(Protocol):
    def combo(self, modifiers: list[str], key: str | None) -> None: ...
    def media(self, key: str) -> None: ...
    def type(self, text: str) -> None: ...


def parse_combo(combo: str) -> tuple[list[str], str | None]:
    """'cmd+shift+p' -> (['cmd', 'shift'], 'p'); 'f5' -> ([], 'f5'). Raises ValueError on bad input."""
    parts = [p.strip().lower() for p in combo.split("+") if p.strip()]
    if not parts:
        raise ValueError("empty key combo")
    mods: list[str] = []
    key: str | None = None
    for p in parts:
        if p in MODIFIERS:
            m = MODIFIERS[p]
            if m not in mods:
                mods.append(m)
            continue
        if key is not None:
            raise ValueError(f"only one non-modifier key per combo: {combo!r}")
        if p in NAMED_KEYS:
            key = NAMED_KEYS[p]
        elif p.startswith("f") and p[1:].isdigit() and 1 <= int(p[1:]) <= 20:
            key = p
        elif len(p) == 1:
            key = p
        else:
            raise ValueError(f"unknown key {p!r} in {combo!r}")
    return mods, key


class PynputKeyboard:
    """Real keyboard via pynput. Imported lazily: pynput needs a display (and on macOS, the
    Accessibility permission for the terminal or Python running the agent)."""

    _MEDIA = {
        "play_pause": "media_play_pause", "next": "media_next", "previous": "media_previous",
        "volume_up": "media_volume_up", "volume_down": "media_volume_down", "mute": "media_volume_mute",
    }

    def __init__(self) -> None:
        from pynput import keyboard  # noqa: PLC0415 (lazy on purpose)

        self._kb = keyboard
        self._ctl = keyboard.Controller()

    def _key(self, name: str):
        k = self._kb.Key
        if len(name) == 1:
            return self._kb.KeyCode.from_char(name)
        attr = {"ctrl": "ctrl", "shift": "shift", "alt": "alt", "cmd": "cmd"}.get(name, name)
        if not hasattr(k, attr):
            raise ValueError(f"this platform has no key {name!r}")
        return getattr(k, attr)

    def combo(self, modifiers: list[str], key: str | None) -> None:
        mods = [self._key(m) for m in modifiers]
        for m in mods:
            self._ctl.press(m)
        try:
            if key is not None:
                self._ctl.tap(self._key(key))
        finally:
            for m in reversed(mods):
                self._ctl.release(m)

    def media(self, key: str) -> None:
        self._ctl.tap(getattr(self._kb.Key, self._MEDIA[key]))

    def type(self, text: str) -> None:
        self._ctl.type(text)


def _run(args: list[str], timeout: float = 30, input_text: str | None = None) -> tuple[bool, str]:
    try:
        p = subprocess.run(args, capture_output=True, text=True, timeout=timeout, input=input_text)
    except FileNotFoundError:
        return False, f"{args[0]} not found"
    except subprocess.TimeoutExpired:
        return False, f"timed out after {timeout:.0f}s"
    out = (p.stdout or p.stderr or "").strip()
    return p.returncode == 0, out[-500:] if p.returncode == 0 else f"exit {p.returncode}: {out[-400:]}"


class Actions:
    def __init__(
        self,
        shell: dict[str, list[str]] | None = None,
        apps: dict[str, str] | None = None,
        keyboard_factory: Callable[[], Keyboard] = PynputKeyboard,
        system: str | None = None,
        runner: Callable[..., tuple[bool, str]] = _run,
        browser: Callable[[str], bool] = webbrowser.open,
    ) -> None:
        self.shell = shell or {}
        self.apps = apps or {}
        self._keyboard_factory = keyboard_factory
        self._keyboard: Keyboard | None = None
        self.system = (system or platform.system()).lower()  # darwin | windows | linux
        self._run = runner
        self._browser = browser

    @property
    def keyboard(self) -> Keyboard:
        if self._keyboard is None:
            self._keyboard = self._keyboard_factory()
        return self._keyboard

    def perform(self, action: dict) -> tuple[bool, str]:
        t = action.get("type")
        try:
            if t == "keys":
                mods, key = parse_combo(str(action.get("keys", "")))
                self.keyboard.combo(mods, key)
                return True, ""
            if t == "media":
                key = action.get("key")
                if key not in MEDIA_KEYS:
                    return False, f"unknown media key {key!r}"
                self.keyboard.media(key)
                return True, ""
            if t == "text":
                self.keyboard.type(str(action.get("text", "")))
                return True, ""
            if t == "url":
                url = str(action.get("url", ""))
                if not url.startswith(("http://", "https://")):
                    return False, "only http(s) URLs can be opened"
                return (True, "") if self._browser(url) else (False, "no browser available")
            if t == "app":
                return self.open_app(str(action.get("name", "")))
            if t == "clipboard":
                return self.set_clipboard(str(action.get("text", "")))
            if t == "shell":
                name = str(action.get("name", ""))
                args = self.shell.get(name)
                if args is None:
                    return False, f"shell command {name!r} is not listed in the agent config"
                return self._run(list(args))
            return False, f"unknown action type {t!r}"
        except ValueError as e:
            return False, str(e)
        except Exception as e:  # noqa: BLE001 - report any platform failure back to the dock
            return False, f"{type(e).__name__}: {e}"

    def open_app(self, name: str) -> tuple[bool, str]:
        if not name:
            return False, "app name is empty"
        name = self.apps.get(name.lower(), name)
        if self.system == "darwin":
            return self._run(["open", "-a", name])
        if self.system == "windows":
            return self._run(["cmd", "/c", "start", "", name])
        exe = shutil.which(name)
        if exe:
            subprocess.Popen([exe], start_new_session=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            return True, ""
        return self._run(["gtk-launch", name])

    def set_clipboard(self, text: str) -> tuple[bool, str]:
        if self.system == "darwin":
            return self._run(["pbcopy"], input_text=text)
        if self.system == "windows":
            return self._run(["powershell", "-NoProfile", "-Command", "Set-Clipboard -Value ([Console]::In.ReadToEnd())"], input_text=text)
        if shutil.which("wl-copy"):
            return self._run(["wl-copy"], input_text=text)
        return self._run(["xclip", "-selection", "clipboard"], input_text=text)

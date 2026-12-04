"""Config loading (TOML, Python 3.11+ tomllib)."""

from __future__ import annotations

import os
import tomllib
from dataclasses import dataclass, field
from pathlib import Path

DEFAULT_PATHS = [
    Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "deskhand" / "agent.toml",
    Path("config.toml"),
]


class ConfigError(Exception):
    pass


@dataclass
class Config:
    phone_url: str
    token: str
    stats_interval: float = 2.0
    shell: dict[str, list[str]] = field(default_factory=dict)
    apps: dict[str, str] = field(default_factory=dict)


def parse(data: dict) -> Config:
    url = data.get("phone_url", "")
    if not isinstance(url, str) or not url.startswith(("ws://", "wss://")):
        raise ConfigError("phone_url must start with ws:// or wss:// (e.g. ws://192.168.1.50:8790/ws)")
    token = data.get("token", "")
    if not isinstance(token, str) or not token or token.startswith("paste-"):
        raise ConfigError("token is missing: copy the laptop pairing token from Deskhand → Settings")
    shell = data.get("shell", {}) or {}
    for name, args in shell.items():
        if not isinstance(args, list) or not args or not all(isinstance(a, str) for a in args):
            raise ConfigError(f"shell.{name} must be a non-empty list of strings (an argument list, no shell)")
    apps = data.get("apps", {}) or {}
    interval = float(data.get("stats_interval", 2.0))
    if interval < 0.5:
        raise ConfigError("stats_interval must be at least 0.5 seconds")
    return Config(url, token, interval, dict(shell), {str(k).lower(): str(v) for k, v in apps.items()})


def load(path: str | None = None) -> Config:
    candidates = [Path(path)] if path else DEFAULT_PATHS
    for p in candidates:
        if p.is_file():
            with p.open("rb") as f:
                return parse(tomllib.load(f))
    raise ConfigError("no config found; copy config.example.toml to ~/.config/deskhand/agent.toml or pass --config")

"""WebSocket client: connects to the phone, reports stats and the active app, runs deck actions."""

from __future__ import annotations

import asyncio
import json
import logging
import platform
import socket
from typing import Callable

from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed, InvalidStatus, InvalidHandshake

from . import stats
from .actions import Actions
from .config import Config

log = logging.getLogger("deskhand.agent")


class Agent:
    def __init__(
        self,
        cfg: Config,
        actions: Actions | None = None,
        snapshot: Callable[[], dict] = stats.snapshot,
        active_app: Callable[[], str | None] = stats.active_app,
        app_poll_s: float = 0.4,
    ) -> None:
        self.cfg = cfg
        self.actions = actions or Actions(cfg.shell, cfg.apps)
        self.snapshot = snapshot
        self.active_app = active_app
        self.app_poll_s = app_poll_s
        self.last_app: str | None = None

    async def _send(self, ws, msg: dict) -> None:
        await ws.send(json.dumps(msg))

    async def _stats_loop(self, ws) -> None:
        while True:
            snap = await asyncio.to_thread(self.snapshot)
            snap.update({"type": "stats", "app": self.last_app})
            await self._send(ws, snap)
            await asyncio.sleep(self.cfg.stats_interval)

    async def _app_loop(self, ws) -> None:
        # Sends the active app as soon as it changes so the dock can switch deck pages within a second.
        while True:
            app = await asyncio.to_thread(self.active_app)
            if app and app != self.last_app:
                self.last_app = app
                await self._send(ws, {"type": "app", "app": app})
            await asyncio.sleep(self.app_poll_s)

    async def _recv_loop(self, ws) -> None:
        async for raw in ws:
            try:
                msg = json.loads(raw)
            except (TypeError, ValueError):
                continue
            if msg.get("type") != "action":
                continue
            action = msg.get("action") or {}
            ok, info = await asyncio.to_thread(self.actions.perform, action)
            log.info("action %s -> %s %s", action.get("type"), "ok" if ok else "failed", info)
            await self._send(ws, {"type": "result", "id": msg.get("id"), "ok": ok, "error": None if ok else info, "output": info if ok else None})

    async def session(self) -> None:
        """One connection: hello, then stats/app/receive loops until the connection drops."""
        headers = {"Authorization": f"Bearer {self.cfg.token}"}
        async with connect(self.cfg.phone_url, additional_headers=headers, ping_interval=20, ping_timeout=20, max_size=1 << 20, open_timeout=10) as ws:
            log.info("connected to %s", self.cfg.phone_url)
            await self._send(ws, {"type": "hello", "host": socket.gethostname(), "os": platform.system().lower()})
            self.last_app = None
            tasks = [asyncio.create_task(c) for c in (self._recv_loop(ws), self._stats_loop(ws), self._app_loop(ws))]
            try:
                done, pending = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
                for t in done:
                    exc = t.exception()
                    if exc and not isinstance(exc, ConnectionClosed):
                        raise exc
            finally:
                for t in tasks:
                    t.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)

    async def run_forever(self) -> None:
        backoff = 1.0
        while True:
            try:
                await self.session()
                backoff = 1.0
            except InvalidStatus as e:
                code = e.response.status_code
                if code == 401:
                    log.error("the phone rejected the token (401): copy the laptop pairing token from Deskhand → Settings")
                else:
                    log.warning("handshake refused: HTTP %s", code)
            except (OSError, ConnectionClosed, InvalidHandshake, asyncio.TimeoutError) as e:
                log.warning("connection to the phone failed: %s", e)
            await asyncio.sleep(backoff)
            backoff = min(backoff * 2, 30.0)

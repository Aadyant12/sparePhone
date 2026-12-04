import asyncio
import json
from pathlib import Path

import pytest

from deskhand_agent.actions import Actions, parse_combo
from deskhand_agent.client import Agent
from deskhand_agent.config import ConfigError, Config, load, parse

ROOT = Path(__file__).resolve().parents[1]


class FakeKeyboard:
    def __init__(self):
        self.calls = []

    def combo(self, modifiers, key):
        self.calls.append(("combo", tuple(modifiers), key))

    def media(self, key):
        self.calls.append(("media", key))

    def type(self, text):
        self.calls.append(("type", text))


def make_actions(**kw):
    kb = FakeKeyboard()
    runs = []

    def runner(args, timeout=30, input_text=None):
        runs.append((args, input_text))
        return True, "done"

    a = Actions(keyboard_factory=lambda: kb, runner=runner, browser=lambda url: True, **kw)
    return a, kb, runs


# ---- config -------------------------------------------------------------------------------

def test_example_config_rejected_until_token_is_set():
    with pytest.raises(ConfigError, match="token"):
        load(str(ROOT / "config.example.toml"))


def test_config_parse_ok_and_validation():
    c = parse({"phone_url": "ws://10.0.0.2:8790/ws", "token": "abc", "shell": {"lock": ["pmset", "displaysleepnow"]}})
    assert c.shell["lock"] == ["pmset", "displaysleepnow"]
    with pytest.raises(ConfigError):
        parse({"phone_url": "http://x", "token": "abc"})
    with pytest.raises(ConfigError):
        parse({"phone_url": "ws://x/ws", "token": "abc", "shell": {"bad": "rm -rf /"}})


# ---- actions ------------------------------------------------------------------------------

def test_parse_combo():
    assert parse_combo("cmd+shift+p") == (["cmd", "shift"], "p")
    assert parse_combo("Ctrl+Alt+Delete") == (["ctrl", "alt"], "delete")
    assert parse_combo("f5") == ([], "f5")
    assert parse_combo("ctrl+`") == (["ctrl"], "`")
    with pytest.raises(ValueError):
        parse_combo("cmd+a+b")
    with pytest.raises(ValueError):
        parse_combo("hyper+x")


def test_keys_media_text():
    a, kb, _ = make_actions()
    assert a.perform({"type": "keys", "keys": "cmd+shift+m"}) == (True, "")
    assert a.perform({"type": "media", "key": "play_pause"}) == (True, "")
    assert a.perform({"type": "text", "text": "hi"}) == (True, "")
    assert kb.calls == [("combo", ("cmd", "shift"), "m"), ("media", "play_pause"), ("type", "hi")]
    ok, msg = a.perform({"type": "media", "key": "eject"})
    assert not ok and "media" in msg


def test_shell_only_runs_listed_commands():
    a, _, runs = make_actions(shell={"lock": ["pmset", "displaysleepnow"]})
    assert a.perform({"type": "shell", "name": "lock"}) == (True, "done")
    ok, msg = a.perform({"type": "shell", "name": "rm -rf /"})
    assert not ok and "not listed" in msg
    assert runs == [(["pmset", "displaysleepnow"], None)]


def test_url_scheme_and_unknown_type():
    a, _, _ = make_actions()
    assert a.perform({"type": "url", "url": "https://claude.ai"}) == (True, "")
    assert a.perform({"type": "url", "url": "file:///etc/passwd"})[0] is False
    assert a.perform({"type": "launch_missiles"})[0] is False


def test_open_app_and_clipboard_per_os():
    a, _, runs = make_actions(system="Darwin", apps={"code": "Visual Studio Code"})
    a.perform({"type": "app", "name": "code"})
    a.perform({"type": "clipboard", "text": "hello"})
    assert runs[0] == (["open", "-a", "Visual Studio Code"], None)
    assert runs[1] == (["pbcopy"], "hello")


# ---- protocol against a fake phone --------------------------------------------------------

def test_agent_protocol_with_fake_phone():
    websockets = pytest.importorskip("websockets")
    from websockets.asyncio.server import serve

    received = []
    results = asyncio.Queue()

    async def handler(ws):
        assert ws.request.headers.get("Authorization") == "Bearer tok"
        await ws.send(json.dumps({"type": "action", "id": "a1", "action": {"type": "keys", "keys": "cmd+t"}}))
        async for raw in ws:
            m = json.loads(raw)
            received.append(m)
            if m["type"] == "result":
                await results.put(m)

    async def main():
        async with serve(handler, "127.0.0.1", 0) as server:
            port = server.sockets[0].getsockname()[1]
            cfg = Config(f"ws://127.0.0.1:{port}/ws", "tok", stats_interval=0.5)
            a, kb, _ = make_actions()
            agent = Agent(cfg, actions=a, snapshot=lambda: {"cpu": 12.0, "ram": 40.0, "gpu": None}, active_app=lambda: "Code", app_poll_s=0.05)
            task = asyncio.create_task(agent.session())
            res = await asyncio.wait_for(results.get(), 5)
            await asyncio.sleep(0.6)
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
            return res, kb

    res, kb = asyncio.run(main())
    assert res == {"type": "result", "id": "a1", "ok": True, "error": None, "output": ""}
    types = [m["type"] for m in received]
    assert types[0] == "hello"
    assert "app" in types and "stats" in types
    assert any(m["type"] == "app" and m["app"] == "Code" for m in received)
    assert kb.calls == [("combo", ("cmd",), "t")]

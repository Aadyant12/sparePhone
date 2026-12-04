#!/usr/bin/env python3
"""Deskhand command-line helper (Python 3 stdlib only).

    export DESKHAND=http://192.168.1.50:8790      # shown in the app and its notification
    export DESKHAND_TOKEN=...                      # admin token from Deskhand → Settings

    tools/dh.py health                     M0: is the server up?
    tools/dh.py status                     accessibility, queue, laptop, keyboard, heartbeat
    tools/dh.py tree [--json]              M1: the current screen (compact text, or JSON + token estimate)
    tools/dh.py act tap n12 | type n4 "hello" | scroll [n3] down | back | home | launch com.android.settings [--fresh]
    tools/dh.py shot out.jpg               M1: screenshot
    tools/dh.py m1-demo                    M1 acceptance: open Settings → Battery and read the percentage via debug endpoints
    tools/dh.py save skills/settings-battery.json
    tools/dh.py skills | skill ID | delete ID
    tools/dh.py run ID [key=value ...]     M2: run a skill (waits) and print outputs
    tools/dh.py reliability ID [N]         M2 acceptance: run N times (default 20), count passes
    tools/dh.py runs [ID] | getrun RUN_ID [--trees] | runshot RUN_ID out.jpg
    tools/dh.py teach PACKAGE "goal" [--act] [--risk medium|high] [--hint name=value ...] [--refresh MIN]
    tools/dh.py trace TRACE_ID [--wait]    M3/M4: follow a teach session until it compiles or fails
    tools/dh.py compile TRACE_ID
    tools/dh.py nightly [--wait]           M5: run the nightly check now
    tools/dh.py repairs [ID] | audit [N] | export DIR
"""

from __future__ import annotations

import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

BASE = os.environ.get("DESKHAND", "").rstrip("/")
TOKEN = os.environ.get("DESKHAND_TOKEN", "")


def die(msg: str, code: int = 1):
    print(msg, file=sys.stderr)
    sys.exit(code)


def call(method: str, path: str, body=None, raw: bool = False, timeout: float = 600):
    if not BASE or not TOKEN:
        die("Set DESKHAND=http://<phone-ip>:8790 and DESKHAND_TOKEN=<admin token> (see Deskhand → Settings).")
    data = None if body is None else (body if isinstance(body, bytes) else json.dumps(body).encode())
    req = urllib.request.Request(BASE + path, data=data, method=method, headers={"Authorization": "Bearer " + TOKEN})
    if data is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            payload = r.read()
    except urllib.error.HTTPError as e:
        payload = e.read()
        if e.code >= 400 and e.code != 422:
            die(f"HTTP {e.code}: {payload.decode(errors='replace')}")
    except urllib.error.URLError as e:
        die(f"cannot reach {BASE}: {e.reason}")
    if raw:
        return payload
    text = payload.decode()
    try:
        return json.loads(text)
    except ValueError:
        return text


def pp(o):
    print(json.dumps(o, indent=2) if not isinstance(o, str) else o)


def act(args: list[str]):
    if not args:
        die("act needs: tap REF | tapAt X Y | type REF TEXT | scroll [REF] DIR | back | home | launch PKG [--fresh]")
    a, rest = args[0], args[1:]
    body = {"action": a}
    if a == "tap":
        body["ref"] = rest[0]
    elif a == "tapAt":
        body.update(x=int(rest[0]), y=int(rest[1]))
    elif a == "type":
        body.update(ref=rest[0], text=" ".join(rest[1:]))
    elif a == "scroll":
        if len(rest) == 2:
            body.update(ref=rest[0], direction=rest[1])
        else:
            body["direction"] = rest[0] if rest else "down"
    elif a == "launch":
        body.update(package=rest[0], fresh="--fresh" in rest)
    return call("POST", "/debug/act", body)


def ref_of(tree_text: str, pattern: str) -> str | None:
    for line in tree_text.splitlines():
        if re.search(pattern, line):
            return line.strip().split(" ", 1)[0]
    return None


def m1_demo():
    """Open Settings, tap into Battery, read the percentage, using only the debug endpoints."""
    print("launch Settings:", act(["launch", "com.android.settings", "--fresh"]))
    time.sleep(2)
    for attempt in range(8):
        tree = call("GET", "/debug/tree?format=text")
        ref = ref_of(tree, r'"Battery"')
        if ref:
            break
        act(["scroll", "down"])
        time.sleep(0.8)
    else:
        die("could not find a 'Battery' row; run `tools/dh.py tree` and look for it")
    print(f"tap Battery ({ref}):", act(["tap", ref]))
    time.sleep(2)
    tree = call("GET", "/debug/tree?format=text")
    hits = [l.strip() for l in tree.splitlines() if re.search(r"\b\d{1,3}\s*%", l)]
    print("lines with a percentage on the Battery screen:")
    for h in hits:
        print("  ", h)
    # Prefer a node whose whole text is just a percentage (the big level readout), not a sentence like
    # "Will turn on at 15%" (Battery Saver's threshold).
    m = None
    for h in hits:
        m = re.search(r'"\s*(\d{1,3})\s*%\s*"', h)
        if m:
            break
    if not m:
        m = re.search(r"\b(\d{1,3})\s*%", "\n".join(hits))
    print("battery percentage:", m.group(1) + "%" if m else "not found")
    full = call("GET", "/debug/tree")
    print("tree size estimate:", full.get("tokensEstimate"), "tokens (M1 target: under ~3000)")


def main(argv: list[str]):
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(__doc__)
        return
    cmd, args = argv[0], argv[1:]
    if cmd == "health":
        print(call("GET", "/health"))
    elif cmd == "status":
        pp(call("GET", "/api/status"))
    elif cmd == "tree":
        if "--json" in args:
            pp(call("GET", "/debug/tree"))
        else:
            print(call("GET", "/debug/tree?format=text"))
    elif cmd == "act":
        pp(act(args))
    elif cmd == "shot":
        out = args[0] if args else "screen.jpg"
        open(out, "wb").write(call("GET", "/debug/screenshot", raw=True))
        print("saved", out)
    elif cmd == "m1-demo":
        m1_demo()
    elif cmd == "save":
        pp(call("POST", "/skills", open(args[0], "rb").read()))
    elif cmd == "skills":
        for s in call("GET", "/skills"):
            print(f"{s['id']:28} v{s['version']:<3} {s['kind']:4} {s['risk']:6} {s['health']:15} {s.get('lastRunStatus', '')}")
    elif cmd == "skill":
        pp(call("GET", f"/skills/{args[0]}"))
    elif cmd == "delete":
        pp(call("DELETE", f"/skills/{args[0]}"))
    elif cmd == "run":
        params = dict(a.split("=", 1) for a in args[1:])
        r = call("POST", f"/skills/{args[0]}/run", {"params": params})
        print(r.get("status"), json.dumps(r.get("outputs")), f"{r.get('durationMs')} ms", r.get("error") or "")
        if r.get("failedStep") is not None:
            print("failed step:", r["failedStep"], "— see: tools/dh.py getrun", r["id"], "--trees")
    elif cmd == "reliability":
        n = int(args[1]) if len(args) > 1 else 20
        passes, times = 0, []
        for i in range(n):
            r = call("POST", f"/skills/{args[0]}/run", {})
            ok = r.get("status") == "pass"
            passes += ok
            times.append(r.get("durationMs", 0))
            print(f"{i + 1:2}/{n} {r.get('status'):18} {json.dumps(r.get('outputs'))} {r.get('durationMs')} ms {'' if ok else r.get('error', '')}")
        print(f"\n{passes}/{n} passed; median {sorted(times)[len(times) // 2]} ms. M2 target: at least {n - 1}/{n}.")
    elif cmd == "runs":
        q = f"?skill={args[0]}" if args else ""
        for r in call("GET", "/runs" + q):
            print(f"{r['id']:28} {r['skillId']:24} {r['trigger']:8} {r['status']:18} {r['durationMs']:>6} ms {json.dumps(r['outputs'])}")
    elif cmd == "getrun":
        pp(call("GET", f"/runs/{args[0]}?trees={'all' if '--trees' in args else 'failed'}"))
    elif cmd == "runshot":
        open(args[1], "wb").write(call("GET", f"/runs/{args[0]}/screenshot", raw=True))
        print("saved", args[1])
    elif cmd == "teach":
        body = {"app": args[0], "goal": args[1], "kind": "act" if "--act" in args else "read", "paramHints": {}}
        it = iter(args[2:])
        for a in it:
            if a == "--risk":
                body["risk"] = next(it)
            elif a == "--hint":
                k, v = next(it).split("=", 1)
                body["paramHints"][k] = v
            elif a == "--refresh":
                body["refreshMinutes"] = int(next(it))
            elif a == "--id":
                body["skillId"] = next(it)
        r = call("POST", "/teach", body)
        print("trace:", r["traceId"], "— follow with: tools/dh.py trace", r["traceId"], "--wait")
    elif cmd == "trace":
        while True:
            t = call("GET", f"/traces/{args[0]}")
            if "--wait" not in args or t["status"] not in ("running", "done"):
                break
            print(f"… {t['status']} ({len(t['steps'])} steps, ${t['costUsd']:.4f})")
            time.sleep(5)
        print("status:", t["status"], "| skill:", t.get("skillId"), "| cost: $%.4f" % t["costUsd"], "|", t.get("compileError") or t.get("reason") or "")
        for s in t["steps"]:
            n = s.get("node") or {}
            label = n.get("text") or n.get("desc") or n.get("id") or ""
            print(f"  {s['index']:2} {s['tool']:7} {'ok ' if s['ok'] else 'ERR'} {json.dumps(s['args'])[:60]:60} {label[:40]}")
    elif cmd == "compile":
        pp(call("POST", f"/traces/{args[0]}/compile", {}))
    elif cmd == "nightly":
        pp(call("POST", "/nightly/run", {}))
        if "--wait" in args:
            before = (call("GET", "/nightly/last") or {}).get("finishedAt")
            while (call("GET", "/nightly/last") or {}).get("finishedAt") == before:
                time.sleep(5)
            pp(call("GET", "/nightly/last"))
    elif cmd == "repairs":
        pp(call("GET", "/repairs" + (f"?skill={args[0]}" if args else "")))
    elif cmd == "audit":
        for e in reversed(call("GET", f"/audit?limit={args[0] if args else 50}")):
            print(time.strftime("%m-%d %H:%M:%S", time.localtime(e["at"] / 1000)), f"{e['kind']:16} {e['actor']:9} {e['summary']}")
    elif cmd == "export":
        out = args[0] if args else "skills"
        os.makedirs(out, exist_ok=True)
        for s in call("GET", "/skills"):
            full = call("GET", f"/skills/{s['id']}")
            with open(os.path.join(out, s["id"] + ".json"), "w") as f:
                json.dump(full["skill"], f, indent=2)
                f.write("\n")
            print("wrote", os.path.join(out, s["id"] + ".json"), "v" + str(s["version"]))
    else:
        die(f"unknown command {cmd!r}; run tools/dh.py --help")


if __name__ == "__main__":
    main(sys.argv[1:])

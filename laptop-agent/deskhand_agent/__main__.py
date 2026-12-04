"""Entry point: python -m deskhand_agent [--config PATH] [--stats] [--test-action JSON]."""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import sys

from . import stats
from .actions import Actions
from .client import Agent
from .config import ConfigError, load


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="deskhand-agent", description="Deskhand laptop agent")
    ap.add_argument("--config", help="path to agent.toml (default: ~/.config/deskhand/agent.toml or ./config.toml)")
    ap.add_argument("--stats", action="store_true", help="print one stats snapshot and the active app, then exit")
    ap.add_argument("--test-action", metavar="JSON", help='run one deck action locally, e.g. \'{"type":"keys","keys":"cmd+space"}\'')
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO, format="%(asctime)s %(levelname)s %(message)s")

    if args.stats:
        stats.snapshot()  # the first cpu_percent() call always returns 0
        import time
        time.sleep(1)
        print(json.dumps({**stats.snapshot(), "app": stats.active_app()}))
        return 0

    try:
        cfg = load(args.config)
    except ConfigError as e:
        print(f"config error: {e}", file=sys.stderr)
        return 2

    if args.test_action:
        ok, info = Actions(cfg.shell, cfg.apps).perform(json.loads(args.test_action))
        print(("ok " if ok else "failed ") + info)
        return 0 if ok else 1

    try:
        asyncio.run(Agent(cfg).run_forever())
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())

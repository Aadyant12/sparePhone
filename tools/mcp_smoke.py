#!/usr/bin/env python3
"""M7 check from a laptop with the official MCP Python SDK (pip install mcp).

    DESKHAND=http://<phone-ip>:8790 DESKHAND_TOKEN=<token> python3 tools/mcp_smoke.py [skill-id]

Lists the tools and skills, then runs one skill (default: settings-battery) through MCP.
Tested against the MCP Python SDK 2.x (it negotiates protocol 2025-11-25 with Deskhand).
"""

import asyncio
import os
import sys

from mcp import ClientSession
from mcp.client.streamable_http import create_mcp_http_client, streamable_http_client


async def main(skill: str) -> None:
    url = os.environ["DESKHAND"].rstrip("/") + "/mcp"
    http = create_mcp_http_client(headers={"Authorization": "Bearer " + os.environ["DESKHAND_TOKEN"]})
    async with http, streamable_http_client(url, http_client=http) as streams:
        async with ClientSession(streams[0], streams[1]) as s:
            init = await s.initialize()
            print("connected:", init.server_info.name, init.server_info.version, "protocol", init.protocol_version)
            print("tools:", [t.name for t in (await s.list_tools()).tools])
            skills = (await s.call_tool("list_skills", {})).structured_content["skills"]
            print("skills:", [(k["id"], k["risk"], k["health"]) for k in skills])
            r = await s.call_tool("run_skill", {"id": skill})
            print("run_skill:", "error" if r.is_error else "ok", r.structured_content)


if __name__ == "__main__":
    asyncio.run(main(sys.argv[1] if len(sys.argv) > 1 else "settings-battery"))

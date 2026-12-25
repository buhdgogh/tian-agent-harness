"""Exchange tool requests and receipts with the desktop workspace."""

import asyncio
import json
from uuid import uuid4

from fastapi import HTTPException


class WorkspaceBridge:
    def __init__(self):
        self.pending: dict[tuple[str, str, bool], tuple[str, asyncio.Future]] = {}

    async def exchange(self, owner, run_id, desktop, request, output, timeout):
        request_id = str(uuid4())
        request = dict(request, requestId=request_id)
        key = run_id, request_id, desktop
        future = asyncio.get_running_loop().create_future()
        self.pending[key] = owner, future
        try:
            await output("workspace_request", {"runId": run_id, "request": request} if desktop else request)
            return await asyncio.wait_for(future, timeout)
        except TimeoutError:
            raise HTTPException(504, "等待工作区回执超时") from None
        finally:
            self.pending.pop(key, None)

    def reply(self, owner, run_id, request_id, desktop, result):
        slot = self.pending.get((run_id, request_id, desktop))
        if not slot or slot[0] != owner or slot[1].done():
            raise HTTPException(404, "工作区请求已结束或不存在")
        if len(json.dumps(result, ensure_ascii=False)) > 1_000_000:
            raise HTTPException(400, "工作区回执过大")
        slot[1].set_result(result)

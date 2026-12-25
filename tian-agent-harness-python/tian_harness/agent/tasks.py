"""Single-writer task and checkpoint journal."""

import asyncio
import logging
from collections.abc import Awaitable, Callable
from pathlib import Path
from uuid import uuid4

from fastapi import APIRouter, Depends, HTTPException, Request
from typing import Annotated

from tian_harness.api.auth import identify
from tian_harness.config import Identity
from tian_harness.persistence.files import ID, atomic_json, load_json, stamp

log = logging.getLogger(__name__)
ACTIVE = {"PENDING", "RUNNING"}


class Tasks:
    def __init__(self, root: Path, workers: int, legacy: Path | None = None):
        self.root = root
        self.legacy = legacy
        self.limit = asyncio.Semaphore(workers)
        self.jobs: dict[str, asyncio.Task] = {}
        self.active_desktop: set[str] = set()
        self.handlers: dict[str, Callable[[dict], Awaitable[object]]] = {}
        self.closing = False

    def path(self, task_id):
        if not ID.fullmatch(task_id):
            raise HTTPException(404, "任务不存在")
        return self.root / f"{task_id}.json"

    def read(self, task_id, owner=None, *, legacy=True):
        path = self.path(task_id)
        item = load_json(path)
        if item is None and legacy and self.legacy is not None:
            item = load_json(self.legacy / path.name)
        if not isinstance(item, dict) or owner is not None and item.get("ownerId") != owner:
            raise HTTPException(404, "任务不存在")
        return item

    @staticmethod
    def view(item):
        fields = ("id", "ownerId", "type", "status", "stage", "progress", "result", "error",
                  "createdAt", "startedAt", "finishedAt", "events")
        return {key: item.get(key) for key in fields}

    def items(self, owner=None, *, include_legacy=True):
        roots = [self.root] + ([self.legacy] if self.legacy and include_legacy else [])
        seen = set()
        for root in roots:
            for path in root.glob("*.json"):
                if not ID.fullmatch(path.stem) or path.stem in seen:
                    continue
                try:
                    item = self.read(path.stem, owner, legacy=root == self.legacy)
                except (HTTPException, ValueError, OSError):
                    continue
                seen.add(path.stem)
                yield item

    def create(self, owner, kind, arguments, task_id=None):
        item = {"id": task_id or uuid4().hex, "ownerId": owner, "type": kind, "status": "PENDING",
                "stage": "等待执行", "progress": 0, "createdAt": stamp(), "events": [],
                "input": arguments, "checkpoints": {}}
        self.write(item)
        return item

    def write(self, item):
        atomic_json(self.path(item["id"]), item)

    def state(self, item, status=None, stage=None, progress=None, **extra):
        if status:
            item["status"] = status
        if stage:
            item["stage"] = stage
            item["events"] = (item.get("events", []) + [stage])[-100:]
        if progress is not None:
            item["progress"] = progress
        item.update(extra)
        self.write(item)

    def checkpoint(self, item, key, value):
        prior = item["checkpoints"].get(key)
        item["checkpoints"][key] = value
        try:
            self.write(item)
        except BaseException:
            if prior is None:
                item["checkpoints"].pop(key, None)
            else:
                item["checkpoints"][key] = prior
            raise

    def queue(self, item):
        task_id = item["id"]
        if task_id not in self.jobs:
            self.jobs[task_id] = asyncio.create_task(self._execute(item), name=task_id)
        return self.view(item)

    def restart(self):
        for item in self.items(include_legacy=False):
            if item["status"] not in ACTIVE:
                continue
            if item["type"] in self.handlers:
                self.queue(item)
            elif item["type"] == "DESKTOP_WORKFLOW":
                self.state(item, "PENDING", "等待桌面会话恢复")

    async def _execute(self, item):
        try:
            async with self.limit:
                self.state(item, "RUNNING", "执行中", startedAt=item.get("startedAt") or stamp())
                result = await self.handlers[item["type"]](item)
                self.state(item, "COMPLETED", "已完成", 100, result=result, finishedAt=stamp())
        except asyncio.CancelledError:
            if not self.closing:
                self.state(item, "CANCELLED", "已取消", finishedAt=stamp())
            raise
        except Exception as failure:
            log.warning("task_failed id=%s type=%s", item["id"], type(failure).__name__)
            message = failure.detail if isinstance(failure, HTTPException) else "后台任务执行失败"
            self.state(item, "FAILED", "执行失败", error=message, finishedAt=stamp())
        finally:
            self.jobs.pop(item["id"], None)

    async def close(self):
        self.closing = True
        jobs = list(self.jobs.values())
        for job in jobs:
            job.cancel()
        await asyncio.gather(*jobs, return_exceptions=True)

    async def cancel(self, owner, task_id):
        row = self.read(task_id, owner, legacy=False)
        if task_id in self.active_desktop:
            raise HTTPException(409, "请在运行该任务的桌面会话中停止")
        if row["status"] in ACTIVE:
            if job := self.jobs.get(task_id):
                job.cancel()
                await asyncio.gather(job, return_exceptions=True)
            row = self.read(task_id, owner, legacy=False)
            if row["status"] in ACTIVE:
                self.state(row, "CANCELLED", "已取消", finishedAt=stamp())
        return self.view(row)


router = APIRouter()
Actor = Annotated[Identity, Depends(identify)]


@router.get("/tasks")
async def list_tasks(request: Request, actor: Actor, type: str | None = None):
    tasks = request.app.state.tasks
    return sorted((tasks.view(item) for item in tasks.items(actor.owner) if not type or item["type"] == type),
                  key=lambda item: item["createdAt"] or "", reverse=True)


@router.get("/tasks/{task_id}")
async def get_task(task_id: str, request: Request, actor: Actor):
    return Tasks.view(request.app.state.tasks.read(task_id, actor.owner))


@router.delete("/tasks/{task_id}")
async def cancel_task(task_id: str, request: Request, actor: Actor):
    return await request.app.state.tasks.cancel(actor.owner, task_id)

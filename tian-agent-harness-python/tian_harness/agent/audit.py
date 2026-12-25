"""Owner-scoped run traces stored in the Java-compatible MySQL tables."""

import time
from contextlib import asynccontextmanager
from contextvars import ContextVar
from datetime import UTC, datetime
from typing import Annotated
from uuid import uuid4

from fastapi import APIRouter, Depends, HTTPException, Request
from sqlalchemy import BigInteger, Column, DateTime, ForeignKey, Integer, String, Table, Text, insert, select

from tian_harness.api.auth import identify
from tian_harness.config import Identity
from tian_harness.persistence.store import metadata, utc_now

runs = Table(
    "agent_run", metadata, Column("id", String(32), primary_key=True),
    Column("owner_id", String(32), nullable=False), Column("kind", String(32), nullable=False),
    Column("task_id", String(32)), Column("parent_run_id", String(32)), Column("status", String(16), nullable=False),
    Column("started_at", DateTime, nullable=False), Column("elapsed_ms", BigInteger, nullable=False),
    Column("event_count", Integer, nullable=False), Column("input_tokens", BigInteger),
    Column("output_tokens", BigInteger), Column("total_tokens", BigInteger), Column("cached_input_tokens", BigInteger),
    Column("cache_eligible_input_tokens", BigInteger), Column("model_elapsed_ms", BigInteger),
)
events = Table(
    "agent_request_log", metadata, Column("run_id", String(32), ForeignKey("agent_run.id", ondelete="CASCADE"), primary_key=True),
    Column("event_no", Integer, primary_key=True), Column("kind", String(16), nullable=False),
    Column("name", Text, nullable=False), Column("provider_id", Text), Column("model_name", Text),
    Column("status", String(16), nullable=False), Column("started_at", DateTime, nullable=False),
    Column("elapsed_ms", BigInteger, nullable=False), Column("input_tokens", Integer), Column("output_tokens", Integer),
    Column("total_tokens", Integer), Column("cached_input_tokens", Integer), Column("reason", String(64)),
)
current_run: ContextVar[list | None] = ContextVar("current_run", default=None)


def audit_event(kind, name, status, started, elapsed, *, provider=None, model=None, usage=None, digest=None, reason=None):
    items = current_run.get()
    if items is None or len(items) >= 250:
        return
    counts = usage or {}
    items.append(dict(
        kind=kind, name=str(name)[:240], status=status, elapsed_ms=elapsed,
        started_at=datetime.fromisoformat(started).replace(tzinfo=None) if isinstance(started, str) else started,
        provider_id=provider, model_name=model, input_tokens=counts.get("inputTokens"),
        output_tokens=counts.get("outputTokens"), total_tokens=counts.get("totalTokens"),
        cached_input_tokens=counts.get("cachedInputTokens"), reason=(reason or digest or "")[:64] or None,
    ))


class Audit:
    def __init__(self, store, mirror=None):
        self.store = store
        self.mirror = mirror

    @asynccontextmanager
    async def start(self, owner, kind, run_id=None, task_id=None):
        run_id = run_id or uuid4().hex
        started, clock = utc_now(), time.monotonic()
        records = []
        token = current_run.set(records)
        status = "COMPLETED"
        try:
            yield run_id
        except BaseException as failure:
            status = "CANCELLED" if type(failure).__name__ in {"CancelledError", "GeneratorExit"} else "FAILED"
            raise
        finally:
            current_run.reset(token)
            successful = [row for row in records if row["kind"] == "MODEL" and row["status"] == "SUCCESS"]
            def total(field):
                values = [row[field] for row in successful if row[field] is not None]
                return sum(values) if values else None

            async with self.store.engine.begin() as conn:
                await conn.execute(insert(runs).values(
                    id=run_id, owner_id=owner, kind=kind, task_id=task_id, status=status,
                    started_at=started, elapsed_ms=int((time.monotonic()-clock)*1000), event_count=len(records),
                    input_tokens=total("input_tokens"), output_tokens=total("output_tokens"), total_tokens=total("total_tokens"),
                    cached_input_tokens=total("cached_input_tokens"),
                    cache_eligible_input_tokens=sum(row["input_tokens"] or 0 for row in successful if row["cached_input_tokens"] is not None) or None,
                    model_elapsed_ms=sum(row["elapsed_ms"] for row in successful) or None,
                ))
                if records:
                    await conn.execute(insert(events), [dict(record, run_id=run_id, event_no=index) for index, record in enumerate(records)])
            if self.mirror:
                try:
                    self.mirror.submit(await self.detail(owner, run_id))
                except OSError:
                    pass

    async def list(self, owner):
        async with self.store.engine.connect() as conn:
            rows = (await conn.execute(select(runs).where(runs.c.owner_id == owner)
                                       .order_by(runs.c.started_at.desc()).limit(150))).mappings().all()
        values = {row["id"]: summary(row) for row in rows}
        if self.mirror:
            for row in await self.mirror.read(owner):
                if row.get("id") not in values and row.get("ownerId") == owner:
                    values[row["id"]] = row
        return sorted(values.values(), key=lambda item: item.get("startedAt", ""), reverse=True)[:150]

    async def detail(self, owner, run_id):
        async with self.store.engine.connect() as conn:
            row = (await conn.execute(select(runs).where(runs.c.owner_id == owner, runs.c.id == run_id))).mappings().first()
            if not row:
                if self.mirror:
                    rows = await self.mirror.read(owner, run_id)
                    if rows and rows[0].get("id") == run_id and rows[0].get("ownerId") == owner:
                        return {"summary": rows[0], "events": rows[1:]}
                raise HTTPException(404, "运行记录不存在")
            entries = (await conn.execute(select(events).where(events.c.run_id == run_id)
                                           .order_by(events.c.event_no))).mappings().all()
        return {"summary": summary(row), "events": [event_view(entry) for entry in entries]}


def public(row):
    def camel(key):
        first, *parts = key.split("_")
        return first + "".join(part.title() for part in parts)

    return {camel(key): value.replace(tzinfo=UTC).isoformat() if isinstance(value, datetime) else value
            for key, value in row.items()}


def summary(row):
    result = public(row)
    result["traceId"] = row["parent_run_id"] or row["id"]
    cached, eligible, count, elapsed = (row[key] for key in
                                       ("cached_input_tokens", "cache_eligible_input_tokens", "output_tokens", "model_elapsed_ms"))
    result["cacheHitRate"] = cached / eligible if cached is not None and eligible else None
    result["outputTokensPerSecond"] = count * 1000 / elapsed if count is not None and elapsed else None
    return result


def event_view(row):
    result = public(row)
    result["provider"] = result.pop("providerId", None)
    result["model"] = result.pop("modelName", None)
    result["callId"] = f"{row['run_id']}-{row['event_no']}" if row["kind"] == "TOOL" else None
    result["argumentDigest"] = row["reason"] if row["kind"] == "TOOL" and len(row["reason"] or "") == 64 else None
    return result


Actor = Annotated[Identity, Depends(identify)]
router = APIRouter()


@router.get("/agent-runs")
async def recent_runs(request: Request, actor: Actor):
    return await request.app.state.audit.list(actor.owner)


@router.get("/agent-runs/trace/{trace_id}")
async def get_trace(trace_id: str, request: Request, actor: Actor):
    return [row for row in await request.app.state.audit.list(actor.owner) if row["traceId"] == trace_id]


@router.get("/agent-runs/{run_id}")
async def get_run(run_id: str, request: Request, actor: Actor):
    return await request.app.state.audit.detail(actor.owner, run_id)


@router.get("/tool-gateway/audits")
async def tool_audits(request: Request, actor: Actor):
    if actor.role != "ADMIN":
        raise HTTPException(403, "此操作需要管理员权限")
    async with request.app.state.audit.store.engine.connect() as conn:
        items = (await conn.execute(select(events).where(events.c.kind == "TOOL")
                                    .order_by(events.c.started_at.desc()).limit(500))).mappings().all()
    return [dict(event_view(row), toolName=row["name"], id=f"{row['run_id']}-{row['event_no']}") for row in items]

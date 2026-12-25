"""Optional ClickHouse trace mirror with a durable retry queue."""

import asyncio
import json
import re
import time
from datetime import datetime
from urllib.parse import urlsplit

import httpx

from tian_harness.persistence.files import ID, atomic_json, load_json

SCHEMA = """CREATE TABLE IF NOT EXISTS agent_trace_spans (
owner_id String, trace_id String, run_id String, parent_run_id String,
sequence UInt32, kind LowCardinality(String), name String,
status LowCardinality(String), started_ms UInt64, elapsed_ms UInt64,
input_tokens Nullable(UInt64), output_tokens Nullable(UInt64), total_tokens Nullable(UInt64),
provider String, model String, call_id String, argument_digest String, payload String,
cached_input_tokens Nullable(UInt64), cache_eligible_input_tokens Nullable(UInt64), model_elapsed_ms Nullable(UInt64)
) ENGINE = ReplacingMergeTree ORDER BY (owner_id, run_id, sequence)"""


class TraceMirror:
    def __init__(self, settings, client):
        self.root = settings.data_dir / "trace-outbox"
        self.client = client
        self.url, self.database = settings.clickhouse_url, settings.clickhouse_database
        endpoint = urlsplit(self.url)
        if (endpoint.scheme not in {"http", "https"} or not endpoint.hostname or endpoint.username or endpoint.query
                or endpoint.fragment or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", self.database)):
            raise ValueError("ClickHouse 配置无效")
        self.auth = (settings.clickhouse_user,
                     settings.clickhouse_password.get_secret_value() if settings.clickhouse_password else "")
        self.ready = False
        self.retry_at = 0.

    def submit(self, detail):
        atomic_json(self.root / (detail["summary"]["id"] + ".json"), detail)

    async def request(self, query, arguments=None, *, database=True):
        params = dict(arguments or {})
        if database:
            params["database"] = self.database
        try:
            response = await self.client.post(self.url, params=params, auth=self.auth, content=query.encode(), timeout=2)
            response.raise_for_status()
            return response.text
        except httpx.HTTPError:
            self.retry_at = time.monotonic() + 15
            raise

    async def cycle(self):
        while True:
            if self.retry_at <= time.monotonic():
                try:
                    for path in sorted(self.root.glob("*.json"))[:100]:
                        if ID.fullmatch(path.stem):
                            await self.flush(load_json(path))
                            path.unlink(missing_ok=True)
                except (httpx.HTTPError, OSError, ValueError, KeyError):
                    self.retry_at = time.monotonic() + 15
            await asyncio.sleep(3)

    async def flush(self, detail):
        if not self.ready:
            await self.request("CREATE DATABASE IF NOT EXISTS " + self.database, database=False)
            await self.request(SCHEMA)
            self.ready = True
        summary = detail["summary"]
        rows = []
        for seq, entry in enumerate([summary] + detail["events"]):
            rows.append(dict(
                owner_id=summary["ownerId"], trace_id=summary["traceId"], run_id=summary["id"],
                parent_run_id=summary.get("parentRunId") or "", sequence=seq,
                kind=entry["kind"] if seq else "RUN", name=entry.get("name") or summary["kind"],
                status=entry["status"], started_ms=int(datetime.fromisoformat(entry["startedAt"]).timestamp()*1000),
                elapsed_ms=entry["elapsedMs"], input_tokens=entry.get("inputTokens"),
                output_tokens=entry.get("outputTokens"), total_tokens=entry.get("totalTokens"),
                provider=entry.get("provider") or "", model=entry.get("model") or "",
                call_id=entry.get("callId") or "", argument_digest=entry.get("argumentDigest") or "",
                payload=json.dumps(entry, ensure_ascii=False), cached_input_tokens=entry.get("cachedInputTokens"),
                cache_eligible_input_tokens=entry.get("cacheEligibleInputTokens"), model_elapsed_ms=entry.get("modelElapsedMs"),
            ))
        await self.request("INSERT INTO agent_trace_spans FORMAT JSONEachRow\n" +
                           "\n".join(json.dumps(row, ensure_ascii=False) for row in rows))

    async def read(self, owner, run=None):
        if self.retry_at > time.monotonic():
            return []
        args = {"param_owner": owner}
        where = "owner_id = {owner:String}"
        if run:
            where += " AND run_id = {run:String}"
            args["param_run"] = run
            order = "ORDER BY sequence ASC LIMIT 251"
        else:
            where += " AND sequence = 0"
            order = "ORDER BY started_ms DESC LIMIT 150"
        try:
            text = await self.request("SELECT payload FROM agent_trace_spans FINAL WHERE " + where + " " + order +
                                      " FORMAT JSONEachRow", args)
            return [json.loads(json.loads(line)["payload"]) for line in text.splitlines() if line]
        except (httpx.HTTPError, ValueError, KeyError):
            return []

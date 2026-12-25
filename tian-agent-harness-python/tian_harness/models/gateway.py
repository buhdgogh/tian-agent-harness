import asyncio
import json
import logging
import os
import re
import tempfile
import time
from collections.abc import AsyncIterator
from pathlib import Path
from urllib.parse import urlsplit

import httpx
from fastapi import HTTPException
from pydantic import SecretStr
from sqlalchemy.exc import IntegrityError
from tian_harness.agent.audit import audit_event
from tian_harness.api.contracts import OPEN_CODE_MODELS, ProviderSettingsInput
from tian_harness.config import Settings
from tian_harness.persistence.store import Store, utc_now

logger = logging.getLogger("uvicorn.error")


def origin(url: str) -> tuple[str, str, int]:
    try:
        parts = urlsplit(url)
        if (parts.scheme not in {"http", "https"} or not parts.hostname or parts.username is not None
                or parts.password is not None or parts.query or parts.fragment
                or any(character.isspace() or ord(character) < 32 for character in url)
                or any(character in url for character in ("\\", "?", "#"))):
            raise ValueError
        port = parts.port
        if port == 0:
            raise ValueError
        return parts.scheme, parts.hostname, port if port is not None else (443 if parts.scheme == "https" else 80)
    except ValueError:
        raise HTTPException(400, "Base URL 必须是有效的 HTTP 或 HTTPS API 地址") from None


def public_settings(version: str, rows: list[dict], cli: bool) -> dict:
    return {"version": version, "providers": [
        {"id": row["provider_id"], "protocol": row["protocol"], "baseUrl": row["base_url"],
         "model": row["model_name"], "priority": row["priority"], "enabled": row["enabled"],
         "hasApiKey": bool(row["api_key_ciphertext"]), "workspaceId": row["workspace_id"],
         "streamUsage": row["stream_usage"], "reasoningEffort": row["reasoning_effort"]}
        for row in rows if row["protocol"] != "OPENCODE_FREE"
    ], "openCodeFree": {"models": OPEN_CODE_MODELS,
                        "hasApiKey": cli and any(row["protocol"] == "OPENCODE_FREE" for row in rows)}}


class ModelGateway:
    def __init__(self, store: Store, settings: Settings, client: httpx.AsyncClient, fallback: dict | None = None):
        self.store, self.client = store, client
        self.allowed = {origin(url) for url in settings.model_allowed_origins}
        self.permits = asyncio.Semaphore(settings.model_concurrency)
        self.settings_lock = asyncio.Lock()
        self.rotation = 0
        self.fallback = fallback
        self.executable = settings.opencode_executable
        self.cli_temp_dir = settings.data_dir / "tmp"
        self.cli_timeout = settings.model_timeout
        self.cli_slots = asyncio.Semaphore(4)

    async def list_settings(self, owner: str) -> dict:
        async with self.store.engine.connect() as conn:
            return public_settings(*(await self.store.model_rows(conn, owner)), bool(self.executable))

    async def save(self, owner: str, request: ProviderSettingsInput) -> dict:
        try:
            async with self.settings_lock, self.store.engine.begin() as conn:
                version, previous = await self.store.model_rows(conn, owner)
                if version != request.version:
                    raise HTTPException(409, "模型配置已更新，请重新加载后保存")
                old = {row["provider_id"]: row for row in previous}
                rows = []
                seen = {"opencode-free"}
                for item in request.providers:
                    if item.id in seen or not item.model.strip():
                        raise HTTPException(400, "模型名称不能为空，提供商 ID 必须唯一")
                    seen.add(item.id)
                    url = item.baseUrl.strip()
                    enabled = item.enabled is not False
                    if origin(url) not in self.allowed and enabled:
                        raise HTTPException(400, "此 Base URL 的来源未加入后端模型地址白名单。")
                    row = dict(owner_id=owner, provider_id=item.id, sort_order=len(rows), protocol=item.protocol,
                               base_url=url, model_name=item.model.strip(), priority=item.priority or 0,
                               enabled=enabled, workspace_id=item.workspaceId, stream_usage=item.streamUsage is not False,
                               reasoning_effort=item.reasoningEffort)
                    secret = item.apiKey.get_secret_value().strip() if item.apiKey else ""
                    if secret:
                        if not re.fullmatch(r"[!-~]{1,4096}", secret):
                            raise HTTPException(400, "API Key 格式无效")
                        if origin(url) not in self.allowed:
                            raise HTTPException(400, "保存 API Key 前请将来源加入模型地址白名单")
                        row["api_key_ciphertext"] = self.store.cipher.encrypt(row, secret)
                    else:
                        before = old.get(item.id)
                        if not before or before["protocol"] != item.protocol or before["base_url"] != url:
                            raise HTTPException(400, "新增模型或修改协议、地址时必须重新输入 API Key")
                        row["api_key_ciphertext"] = before["api_key_ciphertext"]
                    rows.append(row)
                free = request.openCodeFree
                free_key = free.apiKey.get_secret_value().strip() if free and free.apiKey else ""
                if free_key:
                    if free.clear or not re.fullmatch(r"[!-~]{1,4096}", free_key):
                        raise HTTPException(400, "OpenCode API Key 格式无效")
                    row = dict(owner_id=owner, provider_id="opencode-free", sort_order=len(rows),
                               protocol="OPENCODE_FREE", base_url="https://opencode.ai/inference/openai/v1",
                               model_name="opencode-free", priority=0, enabled=False,
                               workspace_id=None, stream_usage=False, reasoning_effort=None)
                    row["api_key_ciphertext"] = self.store.cipher.encrypt(row, free_key)
                    rows.append(row)
                elif (not free or not free.clear) and (legacy := old.get("opencode-free")):
                    rows.append(dict(legacy, sort_order=len(rows)))
                if not await self.store.replace_models(conn, owner, version, rows):
                    raise HTTPException(409, "模型配置已更新，请重新加载后保存")
                return public_settings(*(await self.store.model_rows(conn, owner)), bool(self.executable))
        except IntegrityError:
            raise HTTPException(409, "模型配置已更新，请重新加载后保存") from None

    async def routes(self, owner: str, selected: str | None) -> list[dict]:
        async with self.store.engine.connect() as conn:
            _, rows = await self.store.model_rows(conn, owner)
        if selected and selected.startswith("opencode-free:"):
            model = selected.removeprefix("opencode-free:")
            row = next((value for value in rows if value["protocol"] == "OPENCODE_FREE"), None)
            if not self.executable or model not in OPEN_CODE_MODELS or not row:
                raise HTTPException(400, "OpenCode CLI、模型或 API Key 尚未配置")
            return [dict(row, model_name=model)]
        groups: dict[int, list[dict]] = {}
        for row in rows:
            if (row["enabled"] and row["protocol"] in {"OPENAI_COMPATIBLE", "ANTHROPIC", "DASHSCOPE"}
                    and origin(row["base_url"]) in self.allowed):
                groups.setdefault(row["priority"], []).append(row)
        self.rotation += 1
        candidates = []
        for _, group in sorted(groups.items()):
            start = (self.rotation - 1) % len(group)
            candidates.extend(group[start:] + group[:start])
        if selected:
            match = next((row for row in candidates if row["provider_id"] == selected), None)
            if match is None:
                raise HTTPException(400, "所选模型不可用，请检查模型配置")
            candidates.remove(match)
            candidates.insert(0, match)
        if self.fallback and origin(self.fallback["base_url"]) in self.allowed:
            candidates.append(self.fallback)
        if not candidates:
            raise HTTPException(503, "请在模型配置中添加并启用对话模型")
        return candidates

    async def stream(self, routes: list[dict], messages: list[dict]) -> AsyncIterator[tuple[str, dict]]:
        try:
            await asyncio.wait_for(self.permits.acquire(), timeout=2)
        except TimeoutError:
            raise HTTPException(503, "模型请求较多，请稍后重试") from None
        try:
            for row in routes:
                emitted = False
                attempted = utc_now()
                started = time.monotonic()
                try:
                    usage: dict = {}
                    async for text, counts in self.stream_provider(row, messages):
                        usage.update(counts)
                        if text:
                            emitted = True
                            yield "delta", {"text": text}
                    if not emitted:
                        audit_event("MODEL", "chat", "FAILED", attempted, int((time.monotonic()-started)*1000),
                                    provider=row["provider_id"], model=row["model_name"], reason="EMPTY_RESPONSE")
                        continue
                    elapsed = time.monotonic() - started
                    snapshot = usage_snapshot(usage, row["protocol"], elapsed) if usage else None
                    audit_event("MODEL", "chat", "SUCCESS", attempted, int(elapsed*1000),
                                provider=row["provider_id"], model=row["model_name"], usage=snapshot)
                    if snapshot:
                        yield "usage", snapshot
                    logger.info("Model stream completed provider=%r model=%r", row["provider_id"], row["model_name"])
                    return
                except (httpx.HTTPError, UpstreamError, ValueError) as error:
                    audit_event("MODEL", "chat", "FAILED", attempted, int((time.monotonic()-started)*1000),
                                provider=row["provider_id"], model=row["model_name"], reason=type(error).__name__)
                    if emitted or (isinstance(error, UpstreamError) and not error.retryable):
                        raise HTTPException(502, "模型调用中断或被供应商拒绝，请检查模型配置") from None
            raise HTTPException(502, "模型暂时不可用，请检查提供商配置或稍后重试")
        finally:
            self.permits.release()

    async def stream_provider(self, row: dict, messages: list[dict]):
        # Recheck stored origins before sending credentials, including rows shared with Java.
        protocol = row["protocol"]
        if protocol != "OPENCODE_FREE" and origin(row["base_url"]) not in self.allowed:
            raise UpstreamError("origin")
        secret = row.get("runtime_api_key")
        if isinstance(secret, SecretStr):
            key = secret.get_secret_value()
        else:
            try:
                key = self.store.cipher.decrypt(row)
            except Exception:
                raise UpstreamError("key") from None
        if protocol == "OPENCODE_FREE":
            yield await self.opencode(row["model_name"], key, messages), {}
            return
        base = row["base_url"].rstrip("/")
        payload = {"model": row["model_name"], "messages": messages, "stream": True}
        headers = {"Accept": "text/event-stream"}
        if protocol == "ANTHROPIC":
            url = base + ("/messages" if base.endswith("/v1") else "/v1/messages")
            headers.update({"x-api-key": key, "anthropic-version": "2023-06-01"})
            payload["max_tokens"] = 4096
        elif protocol == "DASHSCOPE":
            url = base.removesuffix("/api/v1") + "/api/v1/services/aigc/text-generation/generation"
            headers.update({"Authorization": f"Bearer {key}", "X-DashScope-SSE": "enable"})
            if row["workspace_id"]:
                headers["X-DashScope-WorkSpace"] = row["workspace_id"]
            payload = {"model": row["model_name"], "input": {"messages": messages},
                       "parameters": {"result_format": "message", "incremental_output": True}}
        else:
            url = base if base.endswith("/chat/completions") else base + "/chat/completions"
            headers["Authorization"] = f"Bearer {key}"
            if row["stream_usage"]:
                payload["stream_options"] = {"include_usage": True}
            if row["reasoning_effort"]:
                payload["reasoning_effort"] = row["reasoning_effort"]
        finished = False
        async with self.client.stream("POST", url, headers=headers, json=payload) as response:
            if response.status_code != 200:
                status = response.status_code
                raise UpstreamError("status", status in {401, 402, 403, 404, 408, 429} or status >= 500)
            async for data in sse_data(response):
                if data == "[DONE]":
                    finished = True
                    break
                chunk = json.loads(data)
                if not isinstance(chunk, dict) or chunk.get("error") or chunk.get("type") == "error" or chunk.get("code"):
                    raise UpstreamError("response")
                delta, usage, finish = decode_chunk(protocol, chunk)
                finished = finished or finish
                yield delta, usage
        if not finished:
            raise UpstreamError("incomplete")

    async def opencode(self, model, key, messages):
        if not self.executable or model not in OPEN_CODE_MODELS:
            raise UpstreamError("opencode unavailable", False)
        executable = Path(self.executable)
        command = str(executable.resolve()) if executable.parent != Path(".") else self.executable
        try:
            async with asyncio.timeout(self.cli_timeout), self.cli_slots:
                temp_dir = self.cli_temp_dir.resolve()
                temp_dir.mkdir(parents=True, exist_ok=True)
                with tempfile.TemporaryDirectory(prefix="tian-opencode-", dir=temp_dir) as directory:
                    root = Path(directory)
                    config = root / "config" / "opencode"
                    config.mkdir(parents=True)
                    (config / "opencode.json").write_text(json.dumps({
                        "share": "disabled", "autoupdate": False,
                        "permissions": [{"action": "*", "resource": "*", "effect": "deny"}],
                        "policies": [{"action": "tool.use", "resource": "*", "effect": "deny"}],
                    }), encoding="utf-8")
                    allow = {"PATH", "PATHEXT", "SYSTEMROOT", "WINDIR", "COMSPEC",
                             "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "SSL_CERT_FILE", "SSL_CERT_DIR", "NODE_EXTRA_CA_CERTS"}
                    env = {name: value for name, value in os.environ.items() if name.upper() in allow}
                    env.update({f"XDG_{name}_HOME": str(root / name.lower()) for name in ("CONFIG", "DATA", "STATE", "CACHE")})
                    env.update(HOME=directory, USERPROFILE=directory, TEMP=directory, TMP=directory, OPENCODE_API_KEY=key)
                    process = await asyncio.create_subprocess_exec(
                        command, "run", "--standalone", "--format", "json", "--title", "Tian Agent Harness",
                        "--model", "opencode/" + model, cwd=root, env=env, stdin=asyncio.subprocess.PIPE,
                        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL, limit=1_000_000,
                    )
                    try:
                        process.stdin.write(json.dumps(messages, ensure_ascii=False).encode())
                        await process.stdin.drain()
                        process.stdin.close()
                        pieces, length = [], 0
                        async for line in process.stdout:
                            if not line.startswith(b"{"):
                                continue
                            event = json.loads(line)
                            if event.get("type") == "error":
                                raise UpstreamError("opencode failed", False)
                            if event.get("type") == "text":
                                result = str((event.get("part") or {}).get("text") or "").replace(key, "[REDACTED]")
                                length += len(result)
                                if length > 1_000_000:
                                    raise UpstreamError("opencode output too large", False)
                                pieces.append(result)
                        if await process.wait() != 0 or not pieces:
                            raise UpstreamError("opencode failed", False)
                        return "\n".join(pieces)
                    finally:
                        if process.returncode is None:
                            process.kill()
                            await process.wait()
        except (OSError, TimeoutError, NotImplementedError):
            raise UpstreamError("opencode unavailable", False) from None


class UpstreamError(Exception):
    def __init__(self, code: str, retryable: bool = True):
        super().__init__(code)
        self.retryable = retryable


async def sse_data(response: httpx.Response):
    lines = []
    async for line in response.aiter_lines():
        if line.startswith("data:"):
            lines.append(line[5:].removeprefix(" "))
        elif not line and lines:
            yield "\n".join(lines)
            lines.clear()
    if lines:
        yield "\n".join(lines)


def decode_chunk(protocol: str, chunk: dict) -> tuple[str, dict, bool]:
    usage = chunk.get("usage") or {}
    if protocol == "ANTHROPIC":
        if chunk.get("type") == "message_start":
            usage = (chunk.get("message") or {}).get("usage") or {}
        delta = chunk.get("delta") or {}
        return delta.get("text") or "", usage, chunk.get("type") == "message_stop"
    if protocol == "DASHSCOPE":
        choices = (chunk.get("output") or {}).get("choices") or []
        choice = choices[0] if choices else {}
        return ((choice.get("message") or {}).get("content") or "", usage,
                choice.get("finish_reason") not in {None, "", "null"})
    choices = chunk.get("choices") or []
    choice = choices[0] if choices else {}
    return (choice.get("delta") or {}).get("content") or "", usage, bool(choice.get("finish_reason"))


def usage_snapshot(usage: dict, protocol: str, seconds: float) -> dict:
    input_tokens = usage.get("prompt_tokens", usage.get("input_tokens", 0)) or 0
    output_tokens = usage.get("completion_tokens", usage.get("output_tokens", 0)) or 0
    cached = (usage.get("prompt_tokens_details") or {}).get("cached_tokens")
    if protocol == "ANTHROPIC":
        cached = usage.get("cache_read_input_tokens")
        input_tokens += (cached or 0) + (usage.get("cache_creation_input_tokens") or 0)
    return {"inputTokens": input_tokens, "outputTokens": output_tokens, "totalTokens": input_tokens + output_tokens,
            "cachedInputTokens": cached, "cacheEligibleInputTokens": input_tokens if cached is not None else None,
            "cacheHitRate": cached / input_tokens if cached is not None and input_tokens else None,
            "outputTokensPerSecond": round(output_tokens / max(seconds, 0.001), 2),
            "estimated": False, "modelElapsedMs": round(seconds * 1000)}

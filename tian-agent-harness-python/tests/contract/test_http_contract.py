import json
import sqlite3

import httpx
import pytest
from fastapi.testclient import TestClient
from pydantic import SecretStr

from tian_harness.app import create_app
from tests.support import ALICE, BOB, PROVIDER, READER, configure

DESKTOP = {**ALICE, "X-Tian-Desktop": "1"}
SESSION_QUERY = {"type": "agent", "workspace": "true"}


def completed_sse(text):
    chunks = [
        {"choices": [{"delta": {"content": text}, "finish_reason": None}]},
        {"choices": [{"delta": {"content": " 完成"}, "finish_reason": "stop"}]},
        {"choices": [], "usage": {"prompt_tokens": 20, "completion_tokens": 5,
                                  "prompt_tokens_details": {"cached_tokens": 8}}},
    ]
    body = "".join(f"data: {json.dumps(chunk)}\n\n" for chunk in chunks) + "data: [DONE]\n\n"
    return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=body.encode())


def parse_events(response):
    return [
        (block.splitlines()[0][6:], json.loads(block.splitlines()[1][5:]))
        for block in response.text.strip().split("\n\n") if block.startswith("event:")
    ]


def test_auth_settings_and_secret_redaction(setup):
    with TestClient(create_app(setup)) as client:
        assert client.get("/api/health").text == "ok"
        assert client.get("/api/model-providers").status_code == 401
        assert client.get("/api/model-providers", headers=READER).status_code == 403
        configured = configure(client, PROVIDER)
        assert configured["providers"][0]["hasApiKey"] is True
        assert "apiKey" not in configured["providers"][0]
        assert client.get("/api/model-providers", headers=BOB).json()["providers"] == []
        body = {"version": configured["version"], "providers": [{**PROVIDER, "apiKey": None}]}
        assert client.put("/api/model-providers", headers=ALICE, json=body).status_code == 200
        assert client.put("/api/model-providers", headers=ALICE, json=body).status_code == 409
        newer = client.get("/api/model-providers", headers=ALICE).json()["version"]
        bad = {**PROVIDER, "baseUrl": "https://elsewhere.test/v1"}
        assert client.put("/api/model-providers", headers=ALICE,
                          json={"version": newer, "providers": [bad]}).status_code == 400
        malformed = {**PROVIDER, "protocol": "unknown", "apiKey": "should-never-be-returned"}
        response = client.put("/api/model-providers", headers=ALICE, json={"version": newer, "providers": [malformed]})
        assert response.status_code == 400 and "should-never-be-returned" not in response.text
    with sqlite3.connect(setup.database_url.split("///", 1)[1]) as conn:
        ciphertext, = conn.execute("SELECT api_key_ciphertext FROM agent_model_provider").fetchone()
        assert b"mock-api-key" not in ciphertext


def test_vue_and_desktop_sse_share_persisted_history(setup):
    prompts = []

    def upstream(request):
        assert str(request.url) == "https://models.test/v1/chat/completions"
        assert request.headers["Authorization"] == "Bearer mock-api-key"
        prompts.append(json.loads(request.content)["messages"])
        return completed_sse("你好")

    transport = httpx.MockTransport(upstream)
    payload = {"chatId": "shared-chat", "message": "我刚创建了 Maven 工程"}
    with TestClient(create_app(setup, transport=transport), client=("127.0.0.1", 50000)) as client:
        configure(client, PROVIDER)
        response = client.post("/api/ai/dispatch/stream", headers=ALICE, json=payload)
        assert response.status_code == 200 and "text/event-stream" in response.headers["content-type"]
        events = parse_events(response)
        assert [kind for kind, _ in events] == ["run", "route", "thinking", "delta", "delta", "usage", "done"]
        usage = dict(events)["usage"]
        assert usage["cacheHitRate"] == 0.4 and usage["cachedInputTokens"] == 8
        assert client.get("/api/ai/sessions", params=SESSION_QUERY, headers=BOB).json() == []
        assert client.get("/api/ai/sessions", params={**SESSION_QUERY, "spaceId": "medical"}, headers=ALICE).json() == []
        assert client.post("/api/ai/desktop-workspace/stream", headers={**DESKTOP, "Origin": "http://localhost:3000"},
                           json=payload).status_code == 403
    with TestClient(create_app(setup, transport=transport), client=("127.0.0.1", 50000)) as client:
        response = client.post("/api/ai/desktop-workspace/stream?auto=true", headers=DESKTOP,
                               json={**payload, "message": "我刚刚做了什么？"})
        assert parse_events(response)[-1] == ("done", {})
        assert [row["content"] for row in prompts[-1]] == ["我刚创建了 Maven 工程", "你好 完成", "我刚刚做了什么？"]
        url = "/api/ai/sessions/shared-chat"
        assert len(client.get(url + "/messages", params=SESSION_QUERY, headers=ALICE).json()) == 4
        assert client.delete(url, params=SESSION_QUERY, headers=BOB).json() is True
        assert len(client.get(url + "/messages", params=SESSION_QUERY, headers=ALICE).json()) == 4
        assert client.delete(url, params=SESSION_QUERY, headers=ALICE).json() is True
        assert client.get(url + "/messages", params=SESSION_QUERY, headers=ALICE).json() == []


def test_stream_failover_and_partial_result(setup):
    calls = []

    def upstream(request):
        model = json.loads(request.content)["model"]
        calls.append(model)
        if model == "unavailable":
            return httpx.Response(429)
        if model == "interrupted":
            return httpx.Response(200, text='data: {"choices":[{"delta":{"content":"partial"}}]}\n\n')
        return completed_sse("备选模型")

    with TestClient(create_app(setup, transport=httpx.MockTransport(upstream))) as client:
        configure(client, {**PROVIDER, "model": "unavailable"},
                  {**PROVIDER, "id": "backup", "model": "working", "priority": 1},
                  {**PROVIDER, "id": "partial", "model": "interrupted", "priority": 2})
        payload = {"chatId": "fallback", "message": "test"}
        assert parse_events(client.post("/api/ai/dispatch/stream", headers=ALICE, json=payload))[-1][0] == "done"
        partial = {**payload, "chatId": "partial", "modelProviderId": "partial"}
        assert parse_events(client.post("/api/ai/dispatch/stream", headers=ALICE, json=partial))[-1][0] == "error"
        assert calls == ["unavailable", "working", "interrupted"]
        assert client.get("/api/ai/sessions/partial/messages", headers=ALICE, params=SESSION_QUERY).json() == []


def test_java_storage_ids_and_knowledge_space_metadata(setup, tmp_path):
    source = tmp_path / "existing-knowledge.sqlite"
    space_id = "a" * 32
    with sqlite3.connect(source) as conn:
        conn.execute("CREATE TABLE knowledge_spaces (space_id, name, medical, deleting, embedding_binding)")
        conn.execute("INSERT INTO knowledge_spaces VALUES (?, '研发空间', 0, 0, NULL)", (space_id,))

    with TestClient(create_app(setup.model_copy(update={"knowledge_db": source}))) as client:
        with sqlite3.connect(setup.database_url.split("///", 1)[1]) as conn:
            row_id = conn.execute(
                "INSERT INTO agent_session (owner_id,memory_space,scope_id,storage_id,title,created_at,updated_at)"
                " VALUES ('alice','medical-agent',?,?, 'Java 历史','2026-01-01','2026-01-01')",
                (space_id, f"u-alice--kb-{space_id}--existing-chat"),
            ).lastrowid
            conn.execute("INSERT INTO agent_session_message (conversation_id,role,content,created_at)"
                         " VALUES (?, 'USER','Java 的原始消息','2026-01-01')", (row_id,))
        assert space_id in {row["id"] for row in client.get("/api/knowledge-base/spaces", headers=ALICE).json()}
        params = {**SESSION_QUERY, "spaceId": space_id}
        rows = client.get("/api/ai/sessions", params=params, headers=ALICE).json()
        assert [row["id"] for row in rows] == ["existing-chat"]
        url = "/api/ai/sessions/existing-chat/messages"
        assert client.get(url, params=params, headers=ALICE).json()[0]["text"] == "Java 的原始消息"
        assert client.get(url, params=params, headers=BOB).json() == []


def test_runtime_fallback_preserves_saved_model_settings(setup):
    calls = []

    def upstream(request):
        calls.append((request.url.path, request.headers.get("Authorization")))
        if request.url.path.endswith("/chat/completions"):
            return httpx.Response(402)
        return httpx.Response(200, text='data: {"output":{"choices":[{"message":{"content":"备用回复"},"finish_reason":"stop"}]}}\n\n')

    fallback = dict(provider_id="java-dashscope-default", protocol="DASHSCOPE",
                    base_url="https://models.test", model_name="qwen-plus",
                    workspace_id=None, runtime_api_key=SecretStr("fallback-fixture"))
    with TestClient(create_app(setup, transport=httpx.MockTransport(upstream), fallback=fallback)) as client:
        saved = configure(client, PROVIDER)
        reply = client.post("/api/ai/dispatch/stream", headers=ALICE,
                            json={"chatId": "with-fallback", "message": "问题"})
        assert ("delta", {"text": "备用回复"}) in parse_events(reply)
        assert client.get("/api/model-providers", headers=ALICE).json() == saved
        assert calls == [
            ("/v1/chat/completions", "Bearer mock-api-key"),
            ("/api/v1/services/aigc/text-generation/generation", "Bearer fallback-fixture"),
        ]


@pytest.mark.parametrize("protocol", ["ANTHROPIC", "DASHSCOPE"])
def test_native_provider_streams(setup, protocol):
    def upstream(request):
        payload = json.loads(request.content)
        if protocol == "ANTHROPIC":
            assert request.url.path == "/v1/messages" and request.headers["x-api-key"] == "mock-api-key"
            assert payload["stream"] is True
            chunks = [
                {"type": "message_start", "message": {"usage": {"input_tokens": 10, "cache_read_input_tokens": 2}}},
                {"type": "content_block_delta", "delta": {"text": "回答"}},
                {"type": "message_delta", "usage": {"output_tokens": 2}},
                {"type": "message_stop"},
            ]
        else:
            assert request.url.path == "/api/v1/services/aigc/text-generation/generation"
            assert payload["parameters"]["incremental_output"] is True
            chunks = [{"output": {"choices": [{"message": {"content": "回答"}, "finish_reason": "stop"}]}}]
        return httpx.Response(200, text="".join(f"data:{json.dumps(chunk)}\n\n" for chunk in chunks))

    with TestClient(create_app(setup, transport=httpx.MockTransport(upstream))) as client:
        configure(client, {**PROVIDER, "protocol": protocol, "baseUrl": "https://models.test"})
        response = client.post("/api/ai/chat/stream", headers=ALICE, json={"chatId": "hello", "message": "问题"})
        assert response.text == "data:回答\n\n"

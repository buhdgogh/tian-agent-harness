import asyncio
import json
import time
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi import HTTPException
from fastapi.testclient import TestClient

from tests.support import ALICE, BOB, PROVIDER, READER, configure
from tian_harness.agent.tasks import Tasks
from tian_harness.agent.workflows import Workflows, validate_plan
from tian_harness.api.contracts import ChatRequest
from tian_harness.app import create_app
from tian_harness.workspace.bridge import WorkspaceBridge

ADMIN = {"Authorization": "Bearer " + "x" * 24}


def answer(text):
    event = {"choices": [{"delta": {"content": text}, "finish_reason": "stop"}]}
    return httpx.Response(200, text=f"data:{json.dumps(event)}\n\ndata:[DONE]\n\n")


def wait_task(client, task_id, actor=ADMIN):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        task = client.get(f"/api/tasks/{task_id}", headers=actor).json()
        if task.get("status") in {"COMPLETED", "FAILED", "CANCELLED"}:
            return task
        time.sleep(.05)
    raise AssertionError("task did not finish")


def test_document_retrieval_wiki_evaluation_and_attachment_isolation(setup):
    def upstream(request):
        system = json.loads(request.content)["messages"][0]["content"]
        if "Wiki" in system:
            return answer(json.dumps({"pages": [{"kind": "CONCEPTS", "title": "事件版本",
                                                  "body": "用 event revision 标识版本", "links": []}]}))
        return answer("使用 event revision [1]。")

    with TestClient(create_app(setup, transport=httpx.MockTransport(upstream))) as client:
        configure(client, PROVIDER, actor=ADMIN)
        denied = client.post("/api/knowledge-base/spaces", headers=ALICE, json={"name": "研发知识库"})
        assert denied.status_code == 403
        space = client.post("/api/knowledge-base/spaces", headers=ADMIN, json={"name": "研发知识库"}).json()["id"]
        files = {"file": ("note.txt", "Use event revision to prevent a lost update. Event revision is persistent.")}
        response = client.post("/api/knowledge-base/upload", headers=ADMIN, data={"spaceId": space}, files=files)
        assert response.status_code == 202
        doc = response.json()["documentId"]
        assert wait_task(client, doc)["status"] == "COMPLETED"
        assert client.post("/api/knowledge-base/upload", headers=ADMIN, data={"spaceId": space}, files=files).status_code == 409
        query = {"spaceId": space, "question": "event revision", "topK": 3}
        retrieved = client.post("/api/knowledge-base/retrieve", headers=ADMIN, json=query).json()["sources"]
        assert retrieved[0]["docId"] == doc
        cited = client.post("/api/knowledge-base/query-with-sources", headers=ADMIN, json=query).json()
        assert cited["sources"][0]["source"] == "note.txt"
        wiki = client.post("/api/knowledge-base/wiki-compile", headers=ADMIN, params={"spaceId": space}).json()
        assert wait_task(client, wiki["id"])["status"] == "COMPLETED"
        graph = client.get("/api/knowledge-base/wiki-graph", headers=ADMIN, params={"spaceId": space}).json()
        page = graph["nodes"][0]["id"]
        assert client.get(f"/api/knowledge-base/wiki-pages/{page}", headers=ADMIN, params={"spaceId": space}).json()["sources"][0]["id"] == doc
        run = client.post("/api/rag-evaluations", headers=ADMIN, json={
            **query, "cases": [{"id":"event","question":"event revision","expectedDocumentIds":[doc]}],
        }).json()
        evaluation = wait_task(client, run["id"])
        assert evaluation["result"]["metrics"]["hitRateAtK"] == 1
        attachment = client.post("/api/ai/sessions/private-case/attachments", headers=ALICE, files=files).json()
        addr = "/api/ai/sessions/private-case/attachments/" + attachment["id"]
        assert client.get(addr, headers=BOB).status_code == 404
        assert client.get(addr, headers=ALICE).content.startswith(b"Use event revision")
        assert client.delete(addr, headers=ALICE).status_code == 204


def test_explicit_beijing_workspace_origin_is_used_for_save_and_retrieval(setup):
    workspace = "https://llm-3x40yesn3p4vcgc7.cn-beijing.maas.aliyuncs.com"
    base_url = workspace + "/compatible-mode/v1"
    provider = {"id": "qwen-embedding", "protocol": "OPENAI_EMBEDDING", "baseUrl": base_url,
                "model": "qwen3.7-text-embedding", "apiKey": "test-key"}
    requests = []

    def upstream(request):
        requests.append(str(request.url))
        assert str(request.url) == base_url + "/embeddings"
        body = json.loads(request.content)
        assert body["model"] == provider["model"]
        return httpx.Response(200, json={"data": [
            {"index": index, "embedding": [1.0, 0.0, 0.0]} for index, _ in enumerate(body["input"])
        ]})

    settings = setup.model_copy(update={
        "model_allowed_origins": [*setup.model_allowed_origins, workspace],
    })
    with TestClient(create_app(settings, transport=httpx.MockTransport(upstream))) as client:
        saved = configure(client, provider, actor=ADMIN)
        assert saved["providers"][0]["baseUrl"] == base_url
        created = client.post("/api/knowledge-base/spaces", headers=ADMIN,
                              json={"name": "Qwen", "embeddingProviderId": provider["id"]})
        assert created.status_code == 201, created.text
        space = created.json()["id"]
        upload = client.post("/api/knowledge-base/upload", headers=ADMIN, data={"spaceId": space},
                             files={"file": ("note.txt", "workspace embedding retrieval example")})
        assert upload.status_code == 202, upload.text
        assert wait_task(client, upload.json()["taskId"])["status"] == "COMPLETED"
        result = client.post("/api/knowledge-base/retrieve", headers=ADMIN,
                             json={"spaceId": space, "question": "example"})
        assert result.status_code == 200
        assert result.json()["sources"][0]["denseScore"] > 0
        assert len(requests) >= 3

        for override in [
            {"baseUrl": workspace.replace("https:", "http:") + "/compatible-mode/v1"},
            {"baseUrl": workspace + ":8443/compatible-mode/v1"},
            {"baseUrl": workspace + ".example.com/compatible-mode/v1"},
            {"baseUrl": "https://nested." + workspace.removeprefix("https://") + "/compatible-mode/v1"},
            {"baseUrl": "https://other-team.cn-beijing.maas.aliyuncs.com/compatible-mode/v1"},
        ]:
            invalid = client.put("/api/model-providers", headers=ADMIN, json={
                "version": saved["version"], "providers": [dict(provider, **override)],
            })
            assert invalid.status_code == 400, invalid.text


def test_workflow_dependency_checkpoint_and_owner_isolation(setup):
    def upstream(request):
        system = json.loads(request.content)["messages"][0]["content"]
        if "dependsOn" in system:
            return answer(json.dumps({"steps": [{"id":"a","objective":"identify issue","dependsOn":[]},
                                                {"id":"b","objective":"resolve issue","dependsOn":["a"]}]}))
        return answer("结果已核对")

    with TestClient(create_app(setup, transport=httpx.MockTransport(upstream))) as client:
        configure(client, PROVIDER, actor=ALICE)
        task = client.post("/api/ai/workflows", headers=ALICE,
                           json={"objective":"分析并说明问题", "chatId":"research", "reviewEnabled":True}).json()
        assert client.get("/api/tasks/" + task["id"], headers=BOB).status_code == 404
        record = wait_task(client, task["id"], ALICE)
        assert record["status"] == "COMPLETED"
        assert [row["id"] for row in record["result"]["steps"]] == ["a", "b"]
        assert len(client.get("/api/ai/sessions/research/messages?type=agent", headers=ALICE).json()) == 2
    with pytest.raises(HTTPException):
        validate_plan([{"id":"a","objective":"cyclic","dependsOn":["a"]}])


def test_desktop_resume_reuses_success_receipt(tmp_path):
    async def run():
        tasks = Tasks(tmp_path, 2)
        bridge = WorkspaceBridge()
        store = SimpleNamespace(append_turn=AsyncMock())
        resources = SimpleNamespace(skill_context=lambda *_: "", attachment_context=lambda *_: "")
        engine = Workflows(SimpleNamespace(workspace_reply_timeout=1, workflow_workers=2),
                           store, tasks, None, resources, None, bridge)
        engine.ask = AsyncMock(side_effect=[
            '{"roles":["EDIT","TEST"]}', '{"action":"WRITE","path":"demo.txt","text":"ok"}',
            '{"action":"FINISH","summary":"写入完成"}',
        ])
        sent = []

        def output(run_id, disconnect=False):
            async def emit(event, payload):
                if disconnect and event == "thinking" and payload.get("step") == 2:
                    raise asyncio.CancelledError
                if event == "workspace_request":
                    request = payload["request"]
                    sent.append(request["action"])
                    bridge.reply("alice", run_id, request["requestId"], True, {"ok": True, "workspacePath": "C:/fixture"})
            return emit

        original = "0" * 32
        device = "a" * 64
        with pytest.raises(asyncio.CancelledError):
            await engine.desktop("alice", "general", ChatRequest(chatId="chat", message="创建文件并运行测试"),
                                 original, device, output(original, True))
        assert sent == ["PREPARE", "WRITE"]
        assert tasks.read(original)["checkpoints"]["tool/EDIT/0"]["state"] == "RETURNED"
        restarted = Tasks(tmp_path, 2)
        engine.tasks = restarted
        engine.ask = AsyncMock(side_effect=['{"action":"TEST","text":"echo verified"}',
                                           '{"action":"FINISH","summary":"测试完成"}', "已写入并测试。"])
        resumed = "1" * 32
        await engine.desktop("alice", "general", ChatRequest(chatId="chat", message="继续完成上述任务"),
                             resumed, device, output(resumed))
        assert sent == ["PREPARE", "WRITE", "PREPARE", "TEST"]
        assert restarted.read(original)["status"] == "COMPLETED"
        store.append_turn.assert_awaited_once()

    asyncio.run(run())


def test_desktop_uncertain_command_requires_explicit_retry(tmp_path):
    async def run():
        tasks = Tasks(tmp_path, 2)
        bridge = WorkspaceBridge()
        store = SimpleNamespace(append_turn=AsyncMock())
        resources = SimpleNamespace(skill_context=lambda *_: "", attachment_context=lambda *_: "")
        engine = Workflows(SimpleNamespace(workspace_reply_timeout=1, workflow_workers=2),
                           store, tasks, None, resources, None, bridge)
        engine.ask = AsyncMock(side_effect=['{"roles":["TEST"]}', '{"action":"TEST","text":"echo verified"}',
                                           '{"action":"FINISH","summary":"通过"}', "测试完成"])
        sent, confirmations = [], []

        def output(run_id, disconnect=False, directory="C:/fixture"):
            async def emit(event, payload):
                if event == "workspace_confirmation":
                    confirmations.append(payload)
                if event == "workspace_request":
                    request = payload["request"]
                    sent.append(request["action"])
                    if disconnect and request["action"] == "TEST":
                        raise asyncio.CancelledError
                    bridge.reply("alice", run_id, request["requestId"], True,
                                 {"ok": True, "workspacePath": directory, "exitCode": 0})
            return emit

        first, resume, device = "a" * 32, "b" * 32, "c" * 64
        with pytest.raises(asyncio.CancelledError):
            await engine.desktop("alice", "general", ChatRequest(chatId="chat", message="只调用测试 Agent 运行测试"),
                                 first, device, output(first, True))
        engine.tasks = Tasks(tmp_path, 2)
        request = ChatRequest(chatId="chat", message="/resume " + first)
        with pytest.raises(HTTPException):
            await engine.desktop("alice", "general", request, resume, device, output(resume))
        assert sent == ["PREPARE", "TEST"]
        assert confirmations[-1]["command"] == "echo verified"
        key = confirmations[-1]["retryKey"]
        with pytest.raises(HTTPException):
            await engine.desktop("alice", "general", request, resume, device, output(resume, directory="C:/other"), key)
        assert sent.count("TEST") == 1
        await engine.desktop("alice", "general", request, resume, device, output(resume), key)
        assert sent.count("TEST") == 2
        assert engine.tasks.read(first)["checkpoints"][key]["state"] == "RETURNED"
        store.append_turn.assert_awaited_once()

    asyncio.run(run())


def test_presets_mcp_and_run_audit(setup):
    def upstream(request):
        body = json.loads(request.content)
        if request.url.host == "mcp.test":
            method = body["method"]
            if method.startswith("notifications/"):
                return httpx.Response(202)
            if method == "initialize":
                result = {"protocolVersion":"2025-06-18"}
            else:
                assert method == "tools/list"
                result = {"tools":[{"name":"lookup","description":"read-only lookup","inputSchema":{"type":"object"}}]}
            return httpx.Response(200, json={"jsonrpc":"2.0","id":body["id"],"result":result})
        assert "保留文件路径" in body["messages"][0]["content"]
        return answer("已应用 Skill")

    settings = setup.model_copy(update={"mcp_allowed_origins": ["https://mcp.test"]})
    with TestClient(create_app(settings, transport=httpx.MockTransport(upstream))) as client:
        configure(client, PROVIDER)
        skill = client.post("/api/skills", headers=ALICE,
                            json={"name":"路径", "description":"将路径保留", "content":"保留文件路径"}).json()
        assert client.get("/api/skills", headers=BOB).json() == []
        model_response = client.post("/api/ai/dispatch/stream", headers=ALICE,
            json={"chatId":"using-skill","message":"描述改动", "skillIds":[skill["id"]]})
        assert "已应用 Skill" in model_response.text and "event:done" in model_response.text
        run_id = client.get("/api/agent-runs", headers=ALICE).json()[0]["id"]
        log = client.get("/api/agent-runs/" + run_id, headers=ALICE).json()
        assert log["events"][0]["kind"] == "MODEL"
        assert client.get("/api/agent-runs/" + run_id, headers=BOB).status_code == 404
        server = client.post("/api/mcp-servers", headers=ALICE, json={
            "url":"https://mcp.test/mcp","token":"example-token","tools":["lookup"],
        }).json()
        assert server["hasToken"] and server["tools"][0]["name"] == "lookup"
        assert "example-token" not in json.dumps(server)
        assert client.get("/api/mcp-servers", headers=BOB).json() == []
        packet = {"jsonrpc":"2.0","id":1,"method":"tools/list"}
        assert client.post("/api/mcp", headers=ALICE, json=packet).status_code == 403
        assert client.post("/api/mcp", headers=READER, json=packet).json()["result"]["tools"]

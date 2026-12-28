"""Configure the FastAPI app and manage backend service lifecycles."""

if __name__ == "__main__":
    import subprocess
    import sys
    from pathlib import Path

    # Reuse the module entry point with user-site packages disabled.
    raise SystemExit(subprocess.call(
        [
            sys.executable, "-s", "-m", "uvicorn", "tian_harness.app:create_app",
            "--factory", "--host", "127.0.0.1", "--port", "18080", *sys.argv[1:],
        ],
        cwd=Path(__file__).resolve().parents[1],
    ))

import asyncio
from contextlib import asynccontextmanager

import httpx
from fastapi import FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse

from tian_harness.agent.audit import Audit
from tian_harness.agent.evolution import Evolution
from tian_harness.agent.tasks import Tasks
from tian_harness.agent.workflows import Workflows
from tian_harness.api.routes import create_router
from tian_harness.config import Settings
from tian_harness.conversation.memory import Memory
from tian_harness.knowledge.service import Knowledge
from tian_harness.models.gateway import ModelGateway
from tian_harness.persistence.clickhouse import TraceMirror
from tian_harness.persistence.store import Store
from tian_harness.tools.mcp import MCP
from tian_harness.tools.resources import ResourceStore
from tian_harness.workspace.bridge import WorkspaceBridge


def create_app(settings: Settings | None = None, *, transport: httpx.AsyncBaseTransport | None = None,
               fallback: dict | None = None) -> FastAPI:
    settings = settings or Settings()
    store = Store(settings)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        try:
            await store.initialize()
            async with httpx.AsyncClient(
                timeout=httpx.Timeout(settings.model_timeout, connect=min(settings.model_timeout, 10)),
                follow_redirects=False, transport=transport,
            ) as client:
                app.state.models = ModelGateway(store, settings, client, fallback)
                app.state.conversations = [asyncio.Lock() for _ in range(64)]
                app.state.resources = ResourceStore(store, settings)
                app.state.tasks = Tasks(settings.data_dir / "tasks",
                                        settings.workflow_workers,
                                        settings.java_data_dir / "tasks" if settings.java_data_dir else None)
                app.state.bridge = WorkspaceBridge()
                app.state.knowledge = Knowledge(settings, store, client, app.state.resources, app.state.tasks, app.state.models)
                await app.state.knowledge.initialize()
                mirror = TraceMirror(settings, client) if settings.clickhouse_url else None
                app.state.audit = Audit(store, mirror)
                app.state.mcp = MCP(store, settings, client, app.state.resources, app.state.knowledge)
                app.state.mcp_origins = settings.cors_origins
                app.state.evolution = Evolution(settings, app.state.tasks, app.state.models)
                app.state.memory = Memory(settings, store, app.state.knowledge, app.state.resources,
                                          app.state.tasks, app.state.models)
                await app.state.memory.initialize()
                app.state.workflows = Workflows(settings, store, app.state.tasks, app.state.models,
                                                app.state.resources, app.state.knowledge, app.state.bridge)
                app.state.tasks.handlers.update(AGENT_WORKFLOW=app.state.workflows.execute,
                                                DOCUMENT_PARSE=app.state.knowledge.index,
                                                WIKI_COMPILE=app.state.knowledge.compile_wiki,
                                                RAG_EVALUATION=app.state.knowledge.evaluate,
                                                HARNESS_EVOLUTION=app.state.evolution.execute,
                                                MEMORY_COMPACTION=app.state.memory.compact)
                app.state.tasks.restart()
                mirror_job = asyncio.create_task(mirror.cycle()) if mirror else None
                try:
                    yield
                finally:
                    if mirror_job:
                        mirror_job.cancel()
                        await asyncio.gather(mirror_job, return_exceptions=True)
                    await app.state.tasks.close()
                    await app.state.resources.close()
        finally:
            await store.engine.dispose()

    app = FastAPI(title="Tian Agent Harness · Python", lifespan=lifespan,
                  docs_url="/api/docs", openapi_url="/api/openapi.json", redoc_url=None)
    app.state.credentials = [(identity, token.get_secret_value().encode()) for identity, token in settings.credentials()]
    app.add_middleware(CORSMiddleware, allow_origins=settings.cors_origins,
                       allow_methods=["GET", "POST", "PUT", "DELETE", "OPTIONS"],
                       allow_headers=["Authorization", "Content-Type"])

    @app.exception_handler(HTTPException)
    async def http_error(_request: Request, error: HTTPException):
        return JSONResponse({"message": error.detail}, status_code=error.status_code, headers=error.headers)

    @app.exception_handler(RequestValidationError)
    async def validation_error(_request: Request, error: RequestValidationError):
        location = ".".join(str(part) for part in error.errors()[0]["loc"])
        return JSONResponse({"message": f"请求参数无效（{location}）"}, status_code=400)

    app.include_router(create_router(settings, store))
    return app

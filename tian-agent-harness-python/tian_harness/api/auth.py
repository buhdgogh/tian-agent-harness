"""Bearer token authentication for HTTP and MCP requests."""

from secrets import compare_digest

from fastapi import HTTPException, Request

from tian_harness.config import Identity


def authenticate(request: Request, *, mcp: bool = False) -> Identity:
    header = request.headers.get("authorization", "")
    if header[:7].lower() == "bearer ":
        token = header[7:].encode("utf-8")
        for identity, secret in request.app.state.credentials:
            if compare_digest(token, secret):
                if (mcp and identity.role == "USER") or (not mcp and identity.role == "MCP_READER"):
                    raise HTTPException(403, "此访问令牌无权使用该接口")
                return identity
    raise HTTPException(401, "访问令牌无效", headers={"WWW-Authenticate": "Bearer"})


async def identify(request: Request) -> Identity:
    return authenticate(request)

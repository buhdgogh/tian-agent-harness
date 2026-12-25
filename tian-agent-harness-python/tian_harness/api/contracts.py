import re
from typing import Literal

from fastapi import HTTPException
from pydantic import BaseModel, Field, SecretStr, field_validator

CHAT_ID = re.compile(r"[A-Za-z0-9_-]{1,128}")
RESERVED_ID = re.compile(r"(?:u-[a-z0-9_]{1,32}|kb-[a-z0-9]{1,32})--", re.IGNORECASE)
ProviderProtocol = Literal["OPENAI_COMPATIBLE", "DASHSCOPE", "ANTHROPIC", "OPENAI_EMBEDDING"]
OPEN_CODE_MODELS = [
    "deepseek-v4.1-flash-free", "glm-5.3-flash-free", "mimo-v2.6-flash-free", "nemotron-3.5-lightning-free",
]


def visible_id(value: str) -> bool:
    return CHAT_ID.fullmatch(value) is not None and RESERVED_ID.match(value) is None


def space_scope(space_id: str | None, workspace: bool) -> str:
    if not space_id or not space_id.strip():
        return "general" if workspace else ""
    if not re.fullmatch(r"medical|[a-f0-9]{32}", space_id):
        raise HTTPException(400, "请选择有效的知识库空间")
    return space_id


def storage_prefix(owner: str, scope: str) -> str:
    return ("" if owner == "admin" else f"u-{owner}--") + (f"kb-{scope}--" if scope else "")


class RecentMessage(BaseModel):
    role: Literal["user", "assistant"]
    content: str = Field(max_length=4000)


class ChatRequest(BaseModel):
    message: str = Field(min_length=1, max_length=12000)
    chatId: str
    spaceId: str | None = None
    modelProviderId: str | None = Field(default=None, pattern=r"^(?:[A-Za-z0-9_-]{1,48}|opencode-free:[A-Za-z0-9_.-]{1,34})$")
    recentMessages: list[RecentMessage] | None = Field(default=None, max_length=12)
    skillIds: list[str] | None = None
    localWorkspace: bool = False

    @field_validator("chatId")
    @classmethod
    def check_id(cls, value: str) -> str:
        if not visible_id(value):
            raise ValueError("会话 ID 无效")
        return value

    @field_validator("message")
    @classmethod
    def check_message(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("消息不能为空")
        return value


class ProviderInput(BaseModel):
    id: str = Field(pattern=r"^[A-Za-z0-9_-]{1,48}$")
    protocol: ProviderProtocol
    baseUrl: str = Field(max_length=500)
    model: str = Field(min_length=1, max_length=160)
    apiKey: SecretStr | None = None
    priority: int | None = Field(default=0, ge=-(2**31), lt=2**31)
    enabled: bool | None = True
    workspaceId: str | None = Field(default=None, pattern=r"^[A-Za-z0-9_-]{1,160}$")
    streamUsage: bool | None = True
    reasoningEffort: str | None = Field(default=None, pattern=r"^[A-Za-z0-9_-]{1,30}$")


class OpenCodeInput(BaseModel):
    apiKey: SecretStr | None = None
    clear: bool = False


class ProviderSettingsInput(BaseModel):
    version: str
    providers: list[ProviderInput] = Field(max_length=20)
    openCodeFree: OpenCodeInput | None = None

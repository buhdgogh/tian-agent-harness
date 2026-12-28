import re
from dataclasses import dataclass
from pathlib import Path

from pydantic import Field, SecretStr, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


DEFAULT_RUNTIME_DIR = Path("runtime")
DEFAULT_KNOWLEDGE_DB = Path("docs/database/knowledge.sqlite")


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="TIAN_", env_file=".env", extra="ignore",
        protected_namespaces=("settings_",), hide_input_in_errors=True,
    )

    admin_token: SecretStr | None = None
    mcp_token: SecretStr | None = None
    users: dict[str, SecretStr] = Field(default_factory=dict)
    database_url: str = "sqlite+aiosqlite:///./docs/database/harness.sqlite"
    model_key_file: Path = DEFAULT_RUNTIME_DIR / "model-settings/storage.key"
    knowledge_db: Path | None = None
    data_dir: Path = DEFAULT_RUNTIME_DIR
    java_data_dir: Path | None = None
    skills_dir: Path | None = None
    mcp_allowed_origins: list[str] = ["https://mcp.jmrp.io"]
    search_api_key: SecretStr | None = None
    mineru_token: SecretStr | None = None
    mineru_base_url: str = "https://mineru.net"
    mineru_timeout: float = Field(default=1800, ge=10, le=3600)
    embedding_provider: str = "local"
    embedding_dimensions: int = Field(default=1024, ge=64, le=8192)
    embedding_base_url: str = "https://dashscope.aliyuncs.com/compatible-mode/v1"
    embedding_api_key: SecretStr | None = None
    embedding_model: str = "text-embedding-v4"
    workflow_workers: int = Field(default=4, ge=1, le=32)
    workspace_reply_timeout: float = Field(default=120, gt=0)
    context_character_budget: int = Field(default=40000, ge=2000)
    memory_compaction_tokens: int = Field(default=12000, ge=1000)
    cross_session_memory: bool = False
    opencode_executable: str | None = None
    milvus_uri: str | None = None
    milvus_token: SecretStr | None = None
    milvus_database: str = "default"
    milvus_collection: str = "knowledge_chunks"
    clickhouse_url: str | None = None
    clickhouse_database: str = "tian_traces"
    clickhouse_user: str = "default"
    clickhouse_password: SecretStr | None = None
    storage_mode: str = "local"
    oss_endpoint: str | None = None
    oss_bucket: str | None = None
    oss_access_key_id: SecretStr | None = None
    oss_access_key_secret: SecretStr | None = None
    cors_origins: list[str] = ["http://localhost:3000", "http://127.0.0.1:3000"]
    model_allowed_origins: list[str] = [
        "https://api.deepseek.com",
        "https://api.openai.com",
        "https://api.anthropic.com",
        "https://dashscope.aliyuncs.com",
        "https://dashscope-intl.aliyuncs.com",
        "https://dashscope-us.aliyuncs.com",
        "https://cn-hongkong.dashscope.aliyuncs.com",
        "https://api.moonshot.cn",
        "https://api.moonshot.ai",
        "https://open.bigmodel.cn",
        "https://api.z.ai",
        "https://api.minimaxi.com",
        "https://api.minimax.io",
        "https://ark.cn-beijing.volces.com",
        "https://api.siliconflow.cn",
        "https://api-inference.modelscope.cn",
        "https://qianfan.baidubce.com",
        "https://api.hunyuan.cloud.tencent.com",
        "https://generativelanguage.googleapis.com",
        "https://api.x.ai",
        "https://api.mistral.ai",
        "https://api.groq.com",
        "https://api.cohere.com",
        "https://openrouter.ai",
        "https://api.together.xyz",
        "https://api.perplexity.ai",
        "https://api.cerebras.ai",
        "https://api.fireworks.ai",
    ]
    model_timeout: float = Field(default=60, gt=0)
    model_concurrency: int = Field(default=8, ge=1)
    history_limit: int = Field(default=40, ge=2, le=200)

    @model_validator(mode="after")
    def check_credentials(self):
        if not self.admin_token and not self.users:
            raise ValueError("请配置 TIAN_ADMIN_TOKEN 或 TIAN_USERS")
        if any(not re.fullmatch(r"[a-z0-9_]{1,32}", owner) or owner == "admin" for owner in self.users):
            raise ValueError("用户 ID 无效")
        tokens = [secret.get_secret_value() for _, secret in self.credentials()]
        if len(tokens) != len(set(tokens)) or any(not re.fullmatch(r"[!-~]{24,}", token) for token in tokens):
            raise ValueError("访问令牌必须唯一且至少包含 24 个可打印 ASCII 字符")
        if "*" in self.cors_origins:
            raise ValueError("请明确配置允许的 Vue 来源")
        return self

    def credentials(self):
        if self.admin_token:
            yield Identity("admin", "ADMIN"), self.admin_token
        if self.mcp_token:
            yield Identity("mcp-reader", "MCP_READER"), self.mcp_token
        for owner, token in self.users.items():
            yield Identity(owner, "USER"), token


@dataclass(frozen=True)
class Identity:
    owner: str
    role: str

"""Run the Python server with the adjacent Java project's MySQL and access settings."""

import argparse
import os
import re
from pathlib import Path

import uvicorn
import yaml
from dotenv import dotenv_values
from pydantic import SecretStr
from sqlalchemy import URL

from .app import create_app
from .config import DEFAULT_RUNTIME_DIR, Settings


def java_settings(root: Path, data_dir: Path | None, mysql_port: int | None) -> Settings:
    root = root.resolve()
    data_dir = (data_dir or Path(os.environ.get("TIAN_DATA_DIR", root / "tmp"))).resolve()
    resources = root / "tian-agent-harness-app/src/main/resources"
    application = resources / "application.yml"
    with application.open(encoding="utf-8") as source:
        java_config = yaml.safe_load(source)
        java = java_config["agent"]
    properties = dotenv_values(root / ".env")
    properties.update(os.environ)
    with (resources / "document-mcp.yml").open(encoding="utf-8") as source:
        document = yaml.safe_load(source)["doc-mcp"]
    access = java["access"]
    users = {item["id"]: item["token"] for item in access.get("users", [])}
    for key, owner in properties.items():
        match = re.fullmatch(r"agent\.access\.users\[(\d+)\]\.id", key)
        if match and owner:
            users[owner] = properties[f"agent.access.users[{match[1]}].token"]
    password = properties.get("AGENT_PERSISTENCE_MYSQL_PASSWORD") or properties.get("MYSQL_PASSWORD")
    if not password:
        raise SystemExit("Java 配置中缺少 MySQL 密码")
    port = mysql_port or int(properties.get("WORKSPACE_MYSQL_PORT") or properties.get("MYSQL_PORT") or "13306")
    database = URL.create(
        "mysql+asyncmy", username=properties.get("AGENT_PERSISTENCE_MYSQL_USERNAME")
        or java["persistence"]["mysql"]["username"], password=password,
        host="127.0.0.1", port=port, database=properties.get("MYSQL_DATABASE") or "tian_ai_agent",
        query={"charset": "utf8mb4"},
    )
    key = data_dir / "model-settings/storage.key"
    if not key.is_file() or key.stat().st_size != 32:
        raise SystemExit("找不到 Java 模型存储密钥，请指定实际 Java 数据目录 --java-data-dir")
    knowledge = root / "data/knowledge.sqlite"
    cli = properties.get("OPENCODE_EXECUTABLE")
    if cli and Path(cli).parent != Path(".") and not Path(cli).is_absolute():
        cli = str((root / cli).resolve())
    use_env_credentials = properties.get("PERSONAL_SETTINGS_ADMIN_ENV_FALLBACK", "").lower() == "true"
    embedding = document["embedding"]
    milvus = document["milvus"]
    vector_backend = properties.get("DOC_MCP_VECTOR_STORE") or document["vector-store"]
    traces = properties.get("CLICKHOUSE_TRACE_ENABLED", "true").lower() == "true"
    storage = java_config["knowledge-base"]
    return Settings(
        database_url=database.render_as_string(hide_password=False),
        model_key_file=key,
        data_dir=Path(properties.get("TIAN_PYTHON_DATA_DIR") or DEFAULT_RUNTIME_DIR),
        model_allowed_origins=[value for value in java["models"]["allowed-user-origins"] if "*" not in value],
        knowledge_db=knowledge if knowledge.is_file() else None,
        java_data_dir=data_dir,
        skills_dir=Path(properties.get("TIAN_SKILLS_DIR") or data_dir / "skills"),
        mcp_allowed_origins=java.get("mcp", {}).get("allowed-origins", []),
        embedding_api_key=properties.get("DASHSCOPE_API_KEY"),
        search_api_key=properties.get("SEARCH_API_KEY") if use_env_credentials else None,
        mineru_token=properties.get("MINERU_TOKEN") if use_env_credentials else None,
        mineru_base_url=document["mineru"]["base-url"],
        embedding_provider=embedding["provider"],
        embedding_model=embedding["model"],
        embedding_dimensions=embedding["dimensions"],
        opencode_executable=cli,
        cross_session_memory=(properties.get("AGENT_MEMORY_LONG_TERM_ENABLED") or
                              str(java["memory"]["long-term"]["enabled"])).lower() == "true",
        milvus_uri=(properties.get("DOC_MCP_MILVUS_URI") or milvus["uri"]) if vector_backend == "milvus" else None,
        milvus_token=properties.get("DOC_MCP_MILVUS_TOKEN") or milvus.get("token"),
        milvus_database=milvus["database-name"],
        milvus_collection=milvus["collection-name"],
        clickhouse_url=(properties.get("CLICKHOUSE_URL") or
                        f"http://127.0.0.1:{int(properties.get('CLICKHOUSE_HTTP_PORT') or 18123)}/") if traces else None,
        clickhouse_database=properties.get("CLICKHOUSE_DB") or "tian_traces",
        clickhouse_user=properties.get("CLICKHOUSE_USER") or "default",
        clickhouse_password=properties.get("CLICKHOUSE_PASSWORD"),
        storage_mode=properties.get("KB_STORAGE_MODE") or storage["storage"]["mode"],
        oss_endpoint=properties.get("OSS_ENDPOINT") or storage["oss"]["endpoint"],
        oss_bucket=properties.get("OSS_BUCKET"),
        oss_access_key_id=properties.get("OSS_ACCESS_KEY_ID"),
        oss_access_key_secret=properties.get("OSS_ACCESS_KEY_SECRET"),
        admin_token=properties.get("AGENT_ACCESS_ADMIN_TOKEN") or properties.get("agent.access.admin-token")
        or access.get("admin-token"),
        mcp_token=properties.get("AGENT_ACCESS_MCP_TOKEN") or properties.get("agent.access.mcp-token")
        or access.get("mcp-token"),
        users=users,
    )


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--java-root", type=Path,
                     default=Path(__file__).resolve().parents[2] / "tian-agent-harness-backend")
    cli.add_argument("--java-data-dir", type=Path)
    cli.add_argument("--mysql-port", type=int)
    cli.add_argument("--port", type=int, default=18080)
    cli.add_argument("--with-java-default-model", action="store_true",
                     help="使用 Java 已配置的 DashScope 默认模型作为运行时备用")
    args = cli.parse_args()
    fallback = None
    if args.with_java_default_model:
        properties = dotenv_values(args.java_root / ".env")
        properties.update(os.environ)
        key = properties.get("SPRING_AI_DASHSCOPE_API_KEY") or properties.get("DASHSCOPE_API_KEY")
        if not key:
            raise SystemExit("Java 配置中缺少 DashScope API Key")
        with (args.java_root / "tian-agent-harness-app/src/main/resources/application.yml").open(encoding="utf-8") as source:
            dashscope = yaml.safe_load(source)["spring"]["ai"]["dashscope"]
        fallback = dict(
            provider_id="java-dashscope-default", protocol="DASHSCOPE", runtime_api_key=SecretStr(key),
            base_url=properties.get("SPRING_AI_DASHSCOPE_BASE_URL") or dashscope.get("base-url")
            or "https://dashscope.aliyuncs.com",
            model_name=properties.get("SPRING_AI_DASHSCOPE_CHAT_OPTIONS_MODEL") or dashscope["chat"]["options"]["model"],
            workspace_id=properties.get("SPRING_AI_DASHSCOPE_WORKSPACE_ID"),
        )
    uvicorn.run(create_app(java_settings(args.java_root, args.java_data_dir, args.mysql_port), fallback=fallback),
                host="127.0.0.1", port=args.port)


if __name__ == "__main__":
    main()

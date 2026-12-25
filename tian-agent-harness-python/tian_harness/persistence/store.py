import json
import os
import tempfile
from datetime import UTC, datetime
from pathlib import Path

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from sqlalchemy import (
    JSON, Boolean, Column, DateTime, ForeignKey, Integer, LargeBinary, MetaData, String,
    Table, Text, UniqueConstraint, delete, event, insert, select, update,
)
from sqlalchemy.dialects.mysql import BIGINT, insert as mysql_insert
from sqlalchemy.dialects.sqlite import insert as sqlite_insert
from sqlalchemy.engine import make_url
from sqlalchemy.ext.asyncio import create_async_engine

from tian_harness.api.contracts import storage_prefix, visible_id
from tian_harness.config import Settings

metadata = MetaData()
row_id = Integer().with_variant(BIGINT(unsigned=True), "mysql")
sessions = Table(
    "agent_session", metadata,
    Column("id", row_id, primary_key=True, autoincrement=True),
    Column("owner_id", String(32), nullable=False), Column("memory_space", String(32), nullable=False),
    Column("scope_id", String(32), nullable=False), Column("storage_id", String(220), nullable=False),
    Column("title", String(255), nullable=False), Column("created_at", DateTime, nullable=False),
    Column("updated_at", DateTime, nullable=False), UniqueConstraint("memory_space", "storage_id"),
)
messages = Table(
    "agent_session_message", metadata,
    Column("id", row_id, primary_key=True, autoincrement=True),
    Column("conversation_id", row_id, ForeignKey("agent_session.id", ondelete="CASCADE"), nullable=False, index=True),
    Column("role", String(16), nullable=False), Column("content", Text, nullable=False),
    Column("tool_calls", JSON), Column("tool_responses", JSON), Column("created_at", DateTime, nullable=False),
)
model_settings = Table(
    "agent_model_settings", metadata,
    Column("owner_id", String(32), primary_key=True), Column("updated_at", DateTime, nullable=False),
)
providers = Table(
    "agent_model_provider", metadata,
    Column("owner_id", String(32), ForeignKey("agent_model_settings.owner_id", ondelete="CASCADE"), primary_key=True),
    Column("provider_id", String(48), primary_key=True), Column("sort_order", Integer, nullable=False),
    Column("protocol", String(24), nullable=False), Column("base_url", String(500), nullable=False),
    Column("model_name", String(160), nullable=False), Column("api_key_ciphertext", LargeBinary(4200), nullable=False),
    Column("priority", Integer, nullable=False), Column("enabled", Boolean, nullable=False),
    Column("workspace_id", String(160)), Column("stream_usage", Boolean, nullable=False),
    Column("reasoning_effort", String(30)), UniqueConstraint("owner_id", "sort_order"),
)
publications = Table(
    "agent_workflow_publication", metadata,
    Column("operation_id", String(32), primary_key=True),
    Column("owner_id", String(32), nullable=False),
    Column("created_at", DateTime, nullable=False),
)


def utc_now() -> datetime:
    return datetime.now(UTC).replace(tzinfo=None)


class CredentialCipher:
    def __init__(self, path: Path):
        self.path = path

    def key(self, *, create: bool) -> bytes:
        if create and not self.path.exists():
            self.path.parent.mkdir(parents=True, exist_ok=True)
            fd, name = tempfile.mkstemp(dir=self.path.parent)
            try:
                with os.fdopen(fd, "wb") as file:
                    file.write(AESGCM.generate_key(bit_length=256))
                    file.flush()
                    os.fsync(file.fileno())
                try:
                    os.link(name, self.path)
                except FileExistsError:
                    pass
            finally:
                Path(name).unlink(missing_ok=True)
        key = self.path.read_bytes()
        if len(key) != 32:
            raise ValueError("模型密钥长度无效")
        return key

    @staticmethod
    def associated_data(row: dict) -> bytes:
        return "\n".join(row[name] for name in ("owner_id", "provider_id", "protocol", "base_url")).encode()

    def encrypt(self, row: dict, secret: str) -> bytes:
        nonce = os.urandom(12)
        return nonce + AESGCM(self.key(create=True)).encrypt(nonce, secret.encode(), self.associated_data(row))

    def decrypt(self, row: dict) -> str:
        envelope = bytes(row["api_key_ciphertext"])
        return AESGCM(self.key(create=False)).decrypt(envelope[:12], envelope[12:], self.associated_data(row)).decode()


class Store:
    def __init__(self, settings: Settings):
        url = make_url(settings.database_url)
        if url.drivername not in {"sqlite+aiosqlite", "mysql+asyncmy"}:
            raise ValueError("数据库连接须使用 sqlite+aiosqlite 或 mysql+asyncmy")
        self.sqlite = url.get_backend_name() == "sqlite"
        if self.sqlite and url.database and url.database != ":memory:":
            Path(url.database).parent.mkdir(parents=True, exist_ok=True)
        self.engine = create_async_engine(url, pool_pre_ping=True, hide_parameters=True)
        self.cipher = CredentialCipher(settings.model_key_file)
        if self.sqlite:
            @event.listens_for(self.engine.sync_engine, "connect")
            def sqlite_setup(connection, _record):
                cursor = connection.cursor()
                cursor.execute("PRAGMA foreign_keys=ON")
                cursor.execute("PRAGMA busy_timeout=5000")
                cursor.close()

    async def initialize(self):
        async with self.engine.begin() as conn:
            if self.sqlite:
                await conn.run_sync(metadata.create_all)
            else:
                for table in metadata.sorted_tables:
                    if table is not publications:
                        await conn.execute(select(table).limit(0))
                await conn.run_sync(lambda connection: publications.create(connection, checkfirst=True))

    def conversation(self, owner: str, memory: str, scope: str, chat_id: str):
        return (
            (sessions.c.owner_id == owner) & (sessions.c.memory_space == memory)
            & (sessions.c.scope_id == scope) & (sessions.c.storage_id == storage_prefix(owner, scope) + chat_id)
        )

    async def list_sessions(self, owner: str, memory: str, scope: str):
        stmt = select(sessions).where(
            sessions.c.owner_id == owner, sessions.c.memory_space == memory, sessions.c.scope_id == scope,
        ).order_by(sessions.c.updated_at.desc(), sessions.c.id.desc())
        prefix = storage_prefix(owner, scope)
        async with self.engine.connect() as conn:
            rows = (await conn.execute(stmt)).mappings().all()
        result = []
        for row in rows:
            chat_id = row.storage_id[len(prefix):]
            if row.storage_id.startswith(prefix) and visible_id(chat_id):
                result.append({"id": chat_id, "title": row.title or "新对话",
                               "updatedAt": row.updated_at.replace(tzinfo=UTC).isoformat()})
        return result

    async def history(self, owner: str, memory: str, scope: str, chat_id: str, limit: int | None = None):
        stmt = select(messages).join(sessions).where(self.conversation(owner, memory, scope, chat_id))
        stmt = stmt.order_by(messages.c.id.asc()) if limit is None else stmt.order_by(messages.c.id.desc()).limit(limit)
        async with self.engine.connect() as conn:
            rows = (await conn.execute(stmt)).mappings().all()
        if limit is not None:
            rows = reversed(rows)
        return [{"messageType": row.role, "text": row.content, "toolCalls": row.tool_calls or [],
                 "responses": row.tool_responses or []} for row in rows]

    async def append_turn(self, owner: str, memory: str, scope: str, chat_id: str, question: str, answer: str,
                          operation_id: str | None = None):
        now = utc_now()
        values = dict(owner_id=owner, memory_space=memory, scope_id=scope, storage_id=storage_prefix(owner, scope) + chat_id,
                      title=question.strip()[:80], created_at=now, updated_at=now)
        if self.sqlite:
            ensure = sqlite_insert(sessions).values(**values).on_conflict_do_nothing(
                index_elements=["memory_space", "storage_id"])
        else:
            ensure = mysql_insert(sessions).values(**values).on_duplicate_key_update(id=sessions.c.id)
        async with self.engine.begin() as conn:
            await conn.execute(ensure)
            row = (await conn.execute(select(sessions.c.id, sessions.c.title).where(
                self.conversation(owner, memory, scope, chat_id)).with_for_update())).one()
            if operation_id:
                existing = (await conn.execute(select(publications.c.owner_id).where(
                    publications.c.operation_id == operation_id).with_for_update())).scalar_one_or_none()
                if existing:
                    if existing != owner:
                        raise ValueError("工作流回执所属账号不一致")
                    return
                await conn.execute(insert(publications).values(operation_id=operation_id, owner_id=owner, created_at=now))
            await conn.execute(insert(messages), [
                dict(conversation_id=row.id, role="USER", content=question, created_at=now),
                dict(conversation_id=row.id, role="ASSISTANT", content=answer, created_at=now),
            ])
            await conn.execute(update(sessions).where(sessions.c.id == row.id).values(
                updated_at=now, title=row.title or values["title"]))

    async def remove_session(self, owner: str, memory: str, scope: str, chat_id: str):
        async with self.engine.begin() as conn:
            await conn.execute(delete(sessions).where(self.conversation(owner, memory, scope, chat_id)))

    async def model_rows(self, conn, owner: str):
        revision = (await conn.execute(select(model_settings.c.updated_at).where(
            model_settings.c.owner_id == owner))).scalar_one_or_none()
        rows = (await conn.execute(select(providers).where(providers.c.owner_id == owner)
                                   .order_by(providers.c.sort_order))).mappings().all()
        return (revision.isoformat(timespec="microseconds") if revision else "0"), [dict(row) for row in rows]

    async def replace_models(self, conn, owner: str, version: str, rows: list[dict]):
        now = utc_now()
        if version == "0":
            await conn.execute(insert(model_settings).values(owner_id=owner, updated_at=now))
        else:
            change = await conn.execute(update(model_settings).where(
                model_settings.c.owner_id == owner,
                model_settings.c.updated_at == datetime.fromisoformat(version),
            ).values(updated_at=now))
            if change.rowcount != 1:
                return False
        await conn.execute(delete(providers).where(providers.c.owner_id == owner))
        if rows:
            await conn.execute(insert(providers), rows)
        return True

    async def knowledge_spaces(self, path: Path | None):
        result = [{"id": "medical", "name": "医疗知识库", "medical": True, "deleting": False,
                   "embeddingModel": None, "embeddingDimensions": None}]
        if path is None:
            return result
        import aiosqlite

        async with aiosqlite.connect(f"{path.resolve().as_uri()}?mode=ro", uri=True) as conn:
            cursor = await conn.execute(
                "SELECT space_id, name, medical, deleting, embedding_binding FROM knowledge_spaces ORDER BY name")
            for space_id, name, medical, deleting, binding in await cursor.fetchall():
                embedding = json.loads(binding) if binding else {}
                value = {"id": space_id, "name": name, "medical": bool(medical), "deleting": bool(deleting),
                         "embeddingModel": embedding.get("model"), "embeddingDimensions": embedding.get("dimensions")}
                if space_id == "medical":
                    result[0] = value
                else:
                    result.append(value)
        return result

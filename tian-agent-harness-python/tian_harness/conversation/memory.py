"""Threshold-based conversation compaction and opt-in scoped retrieval."""

import hashlib
import json
import struct
from functools import lru_cache

from fastapi import HTTPException
from sqlalchemy import JSON, Column, DateTime, Integer, String, Table, Text, delete, func, select, update
from sqlalchemy.dialects.mysql import insert as mysql_insert
from sqlalchemy.dialects.sqlite import insert as sqlite_insert

from tian_harness.api.contracts import storage_prefix
from tian_harness.knowledge.service import complete, cosine, decode_vector, object_answer
from tian_harness.persistence.files import stamp
from tian_harness.persistence.store import messages, metadata, sessions, utc_now

summaries = Table(
    "agent_memory_summary", metadata, Column("memory_key", String(300), primary_key=True),
    Column("summary_text", Text, nullable=False), Column("facts_json", JSON, nullable=False),
    Column("source_message_count", Integer, nullable=False), Column("updated_at", String(40), nullable=False),
)
profiles = Table(
    "agent_account_profile", metadata, Column("owner_id", String(32), primary_key=True),
    Column("facts_json", JSON, nullable=False), Column("preferences_json", JSON, nullable=False),
    Column("updated_at", DateTime, nullable=False),
)
FACTS = {"role", "occupation", "industry", "skill_level", "technical_stack", "expertise", "learning_goal", "current_project"}
PREFS = {"language", "answer_style", "detail_level", "output_format", "code_style", "preferred_frameworks"}


@lru_cache(maxsize=1)
def encoder():
    try:
        import tiktoken

        return tiktoken.get_encoding("cl100k_base")
    except (ImportError, OSError, ValueError):
        return None


@lru_cache(maxsize=4096)
def count_tokens(text):
    codec = encoder()
    if codec:
        return len(codec.encode_ordinary(text))
    return (len(text.encode()) + 1) // 2


class Memory:
    def __init__(self, settings, store, knowledge, resources, tasks, models):
        self.settings, self.store, self.knowledge = settings, store, knowledge
        self.resources, self.tasks, self.models = resources, tasks, models

    def key(self, owner, memory, scope, chat):
        return memory + ":" + storage_prefix(owner, scope) + chat

    async def initialize(self):
        async with self.knowledge.db() as conn:
            await conn.execute("""CREATE TABLE IF NOT EXISTS semantic_memories(
                memory_id TEXT PRIMARY KEY, owner_id TEXT NOT NULL,memory_text TEXT NOT NULL,
                metadata_json TEXT NOT NULL,vector BLOB NOT NULL,updated_at TEXT NOT NULL)""")
            await conn.commit()

    async def load(self, owner, memory, scope, chat, question):
        key = self.key(owner, memory, scope, chat)
        async with self.store.engine.connect() as conn:
            item = (await conn.execute(select(summaries.c.summary_text).where(summaries.c.memory_key == key))).scalar_one_or_none()
            profile = (await conn.execute(select(profiles).where(profiles.c.owner_id == owner))).mappings().first()
        blocks = ["会话历史摘要：" + item[:8000]] if item else []
        if profile:
            blocks.append("用户明确提供的偏好和非敏感事实：" + json.dumps(
                {"facts": profile.facts_json, "preferences": profile.preferences_json}, ensure_ascii=False)[:2400])
        if self.settings.cross_session_memory and scope not in {"medical", ""}:
            namespace = f"{memory}:{owner}:{scope}"
            async with self.knowledge.db() as conn:
                found = await (await conn.execute(
                    "SELECT memory_text, vector FROM semantic_memories WHERE owner_id=? AND memory_id<>? "
                    "ORDER BY updated_at DESC LIMIT 200",
                    (namespace, "summary_" + hashlib.sha256(key.encode()).hexdigest()[:32]))).fetchall()
            if found:
                try:
                    vectors = await self.knowledge.embeddings([question[:2000]])
                    if vectors:
                        scores = sorted(((cosine(vectors[0], decode_vector(row[1])), row[0]) for row in found), reverse=True)
                        blocks.extend("同账号同空间的相关摘要：" + text[:1200] for score, text in scores[:3] if score >= .4)
                except HTTPException:
                    pass
        return "\n\n".join(blocks)

    async def consider(self, owner, memory, scope, chat, recent, selected):
        if scope == "medical" or memory == "medical-rag" or (self.resources.session_path(owner, scope, chat) / ".private").exists():
            return
        if sum(count_tokens(row["content"]) for row in recent) < self.settings.memory_compaction_tokens:
            return
        key = self.key(owner, memory, scope, chat)
        if any(task["input"].get("key") == key and task["status"] in {"PENDING", "RUNNING"}
               for task in self.tasks.items(owner, include_legacy=False) if task["type"] == "MEMORY_COMPACTION"):
            return
        async with self.store.engine.connect() as conn:
            previous = (await conn.execute(select(summaries.c.source_message_count).where(summaries.c.memory_key == key))).scalar_one_or_none()
            count = (await conn.execute(select(func.count(messages.c.id)).select_from(messages.join(sessions)).where(
                self.store.conversation(owner, memory, scope, chat)))).scalar_one()
        if previous and count - previous < 12:
            return
        self.tasks.queue(self.tasks.create(owner, "MEMORY_COMPACTION",
                                          dict(key=key, memory=memory, scope=scope, chat=chat, model=selected)))

    async def compact(self, item):
        args, owner = item["input"], item["ownerId"]
        owner_path = self.resources.session_path(owner, args["scope"], args["chat"])
        if (owner_path / ".private").exists():
            return {"compacted": False}
        async with self.store.engine.connect() as conn:
            old = (await conn.execute(select(summaries).where(summaries.c.memory_key == args["key"]))).mappings().first()
            count = (await conn.execute(select(func.count(messages.c.id)).select_from(messages.join(sessions)).where(
                self.store.conversation(owner, args["memory"], args["scope"], args["chat"])))).scalar_one()
        recent = await self.store.history(owner, args["memory"], args["scope"], args["chat"], 80)
        text = [{"role": row["messageType"], "text": row["text"][:3000]} for row in recent
                if row["messageType"] in {"USER", "ASSISTANT"} and not row["toolCalls"]]
        if not text:
            return {"compacted": False}
        raw = await complete(self.models, owner, [
            {"role":"system","content": "合并历史摘要和聊天记录，返回 JSON 对象 summary、facts、preferences。"
             "事实和偏好只提取用户明确陈述的非敏感稳定信息。不要保存姓名、联系方式、医疗数据、凭据、文件内容或隐含属性。"},
            {"role":"user","content": json.dumps({"summary": old.summary_text if old else "", "messages": text},
                                               ensure_ascii=False)[-40000:]},
        ], args.get("model"))
        result = object_answer(raw)
        result_text = result.get("summary")
        if not isinstance(result_text, str) or not result_text.strip():
            raise HTTPException(502, "模型没有提供会话摘要")
        result_text = result_text[:8000]
        facts, preferences = allowed_values(result.get("facts"), FACTS), allowed_values(result.get("preferences"), PREFS)
        if (owner_path / ".private").exists():
            return {"compacted": False}
        async with self.store.engine.begin() as conn:
            exists = (await conn.execute(select(sessions.c.id).where(
                self.store.conversation(owner, args["memory"], args["scope"], args["chat"])).with_for_update())).first()
            if not exists:
                return {"compacted": False}
            values = dict(memory_key=args["key"], summary_text=result_text, facts_json=facts,
                          source_message_count=count, updated_at=stamp())
            await conn.execute(self.upsert(summaries, values, "memory_key"))
            if facts or preferences:
                past = (await conn.execute(select(profiles).where(profiles.c.owner_id == owner).with_for_update())).mappings().first()
                values = dict(owner_id=owner, facts_json={**(past.facts_json or {} if past else {}), **facts},
                              preferences_json={**(past.preferences_json or {} if past else {}), **preferences}, updated_at=utc_now())
                await conn.execute(self.upsert(profiles, values, "owner_id"))
        if self.settings.cross_session_memory and args["scope"]:
            try:
                vectors = await self.knowledge.embeddings([result_text])
                if vectors:
                    key = "summary_" + hashlib.sha256(args["key"].encode()).hexdigest()[:32]
                    vector = struct.pack(f"<{len(vectors[0])}f", *vectors[0])
                    async with self.knowledge.db() as conn:
                        await conn.execute("INSERT INTO semantic_memories VALUES(?,?,?,?,?,?) "
                                           "ON CONFLICT(memory_id) DO UPDATE SET memory_text=excluded.memory_text,"
                                           "vector=excluded.vector,updated_at=excluded.updated_at",
                                           (key, f"{args['memory']}:{owner}:{args['scope']}", result_text, "{}", vector, stamp()))
                        await conn.commit()
            except HTTPException:
                pass
        return {"compacted": True, "sourceMessageCount": count}

    def upsert(self, table, values, key):
        updates = {name: value for name, value in values.items() if name != key}
        if self.store.sqlite:
            return sqlite_insert(table).values(**values).on_conflict_do_update(index_elements=[key], set_=updates)
        return mysql_insert(table).values(**values).on_duplicate_key_update(**updates)

    async def remove(self, owner, memory, scope, chat):
        key = self.key(owner, memory, scope, chat)
        async with self.store.engine.begin() as conn:
            await conn.execute(delete(summaries).where(summaries.c.memory_key == key))
        async with self.knowledge.db() as conn:
            await conn.execute("DELETE FROM semantic_memories WHERE memory_id=?",
                               ("summary_" + hashlib.sha256(key.encode()).hexdigest()[:32],))
            await conn.commit()


def allowed_values(values, keys):
    if not isinstance(values, dict):
        return {}
    return {key: value.strip()[:160] for key, value in values.items()
            if key in keys and isinstance(value, str) and value.strip()}

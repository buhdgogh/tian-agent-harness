"""Account-scoped presets, credentials and session-only attachments."""

import asyncio
import hashlib
import io
import json
import os
import re
import zipfile
from html.parser import HTMLParser
from pathlib import Path
from typing import Annotated, Literal
from urllib.parse import quote
from uuid import uuid4

import yaml
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from fastapi import APIRouter, Depends, File, HTTPException, Request, Response, UploadFile
from pydantic import BaseModel, Field, SecretStr
from sqlalchemy import Boolean, Column, LargeBinary, String, Table, Text, delete, insert, select, update

from tian_harness.api.auth import identify
from tian_harness.api.contracts import space_scope, storage_prefix, visible_id
from tian_harness.config import Identity, Settings
from tian_harness.persistence.files import ID, atomic_json, load_json, stamp
from tian_harness.persistence.store import Store, metadata

presets = Table(
    "agent_preset", metadata, Column("owner_id", String(32), primary_key=True),
    Column("preset_kind", String(16), primary_key=True), Column("preset_id", String(32), primary_key=True),
    Column("name", String(100), nullable=False), Column("description", String(500), nullable=False),
    Column("content", Text, nullable=False), Column("enabled", Boolean, nullable=False),
)
credentials = Table(
    "agent_tool_credential", metadata, Column("owner_id", String(32), primary_key=True),
    Column("tool", String(16), primary_key=True), Column("ciphertext", LargeBinary, nullable=False),
)
MAX_UPLOAD = 20 * 1024 * 1024
MAX_TEXT = 3_000_000


def safe_path(root: Path, *parts: str) -> Path:
    base = root.resolve()
    path = base.joinpath(*parts).resolve()
    if not path.is_relative_to(base):
        raise HTTPException(400, "文件路径无效")
    if os.name == "nt" and len(str(path)) >= 220 and not str(path).startswith("\\\\?\\"):
        name = str(path)
        return Path("\\\\?\\UNC\\" + name[2:] if name.startswith("\\\\") else "\\\\?\\" + name)
    return path


class TextHTML(HTMLParser):
    def __init__(self):
        super().__init__()
        self.items = []
        self.hidden = 0

    def handle_starttag(self, tag, attrs):
        if tag in {"script", "style"}:
            self.hidden += 1

    def handle_endtag(self, tag):
        if tag in {"script", "style"}:
            self.hidden = max(0, self.hidden - 1)

    def handle_data(self, data):
        if not self.hidden:
            self.items.append(data)


def parse_document(name: str, content: bytes) -> str:
    suffix = Path(name).suffix.lower()
    if suffix == ".pdf":
        from pypdf import PdfReader

        reader = PdfReader(io.BytesIO(content))
        pieces = [page.extract_text() or "" for page in reader.pages[:500]]
        text = "\n".join(pieces)
    elif suffix in {".docx", ".pptx", ".xlsx"}:
        from defusedxml.ElementTree import fromstring

        patterns = {".docx": r"word/document\.xml", ".pptx": r"ppt/slides/slide[0-9]+\.xml",
                    ".xlsx": r"xl/(?:sharedStrings\.xml|worksheets/sheet[0-9]+\.xml)"}
        with zipfile.ZipFile(io.BytesIO(content)) as archive:
            parts = [entry for entry in archive.infolist() if re.fullmatch(patterns[suffix], entry.filename)]
            if not parts or len(parts) > 500 or sum(entry.file_size for entry in parts) > 30_000_000:
                raise ValueError("附件超出解析限制")
            text = "\n".join(
                " ".join(node.text for node in fromstring(archive.read(entry)).iter()
                         if node.text and node.tag.rsplit("}", 1)[-1] in {"t", "v"})
                for entry in parts
            )
    elif suffix in {".txt", ".md", ".csv", ".json", ".html", ".htm", ".xml", ".log", ".tsv", ".rst"}:
        try:
            text = content.decode("utf-8-sig")
        except UnicodeDecodeError:
            text = content.decode("gb18030")
        if suffix in {".html", ".htm"}:
            parser = TextHTML()
            parser.feed(text)
            text = "\n".join(parser.items)
    else:
        raise ValueError("此文件格式暂不可解析")
    if not text.strip() or len(text) > MAX_TEXT:
        raise ValueError("无法提取有效文本，或文本超出解析限制")
    return text


class PresetInput(BaseModel):
    name: str = Field(min_length=1, max_length=100)
    description: str = Field(default="", max_length=500)
    content: str = Field(min_length=1, max_length=60000)
    enabled: bool = True


class ResourceStore:
    def __init__(self, store: Store, settings: Settings):
        self.store, self.settings = store, settings
        self.root = settings.data_dir
        self.skills = settings.skills_dir or self.root / "skills"
        self.attachments = (settings.java_data_dir or self.root) / "session-attachments"
        self.lock = asyncio.Lock()
        self.attachment_jobs: set[asyncio.Task] = set()

    async def close(self):
        jobs = list(self.attachment_jobs)
        for job in jobs:
            job.cancel()
        await asyncio.gather(*jobs, return_exceptions=True)

    def skill_path(self, owner, preset_id):
        if not ID.fullmatch(preset_id):
            raise HTTPException(404, "Skill 不存在")
        return safe_path(self.skills, owner, preset_id, "SKILL.md")

    def read_skill(self, owner, preset_id):
        path = self.skill_path(owner, preset_id)
        try:
            if path.stat().st_size > 300000:
                return None
            document = path.read_text(encoding="utf-8-sig")
            match = re.match(r"\A---\s*\n(.*?)\n---\s*\n(.*)\Z", document, re.DOTALL)
            if not match:
                return None
            header = yaml.safe_load(match[1])
            if not isinstance(header, dict):
                return None
            return {"id": preset_id, "name": str(header["name"]), "description": str(header.get("description", "")),
                    "enabled": header.get("enabled", True) is True, "content": match[2]}
        except (OSError, KeyError, ValueError, yaml.YAMLError):
            return None

    async def list_presets(self, owner, skill):
        if skill:
            directory = safe_path(self.skills, owner)
            result = [self.read_skill(owner, path.name) for path in directory.glob("*") if ID.fullmatch(path.name)]
            return sorted((row for row in result if row), key=lambda row: (row["name"], row["id"]))
        async with self.store.engine.connect() as conn:
            rows = (await conn.execute(select(presets).where(
                presets.c.owner_id == owner, presets.c.preset_kind == "PROMPT_TEMPLATE").order_by(presets.c.name))).mappings()
            return [{"id": row.preset_id, "name": row.name, "description": row.description,
                     "content": row.content, "enabled": row.enabled} for row in rows]

    async def set_preset(self, owner, skill, body, preset_id=None):
        create = preset_id is None
        preset_id = preset_id or uuid4().hex
        if not ID.fullmatch(preset_id):
            raise HTTPException(404, "预设不存在")
        values = body.model_dump()
        if not values["name"].strip() or not values["content"].strip():
            raise HTTPException(400, "名称和内容不能为空")
        async with self.lock:
            if skill:
                target = self.skill_path(owner, preset_id)
                if not create and not target.is_file():
                    raise HTTPException(404, "Skill 不存在")
                target.parent.mkdir(parents=True, exist_ok=True)
                temp = target.parent / f".{uuid4().hex}.tmp"
                try:
                    header = yaml.safe_dump({key: values[key] for key in ("name", "description", "enabled")}, allow_unicode=True)
                    temp.write_text(f"---\n{header}---\n{values['content']}", encoding="utf-8")
                    temp.replace(target)
                finally:
                    temp.unlink(missing_ok=True)
            else:
                async with self.store.engine.begin() as conn:
                    where = (presets.c.owner_id == owner) & (presets.c.preset_id == preset_id) & (presets.c.preset_kind == "PROMPT_TEMPLATE")
                    if create:
                        await conn.execute(insert(presets).values(owner_id=owner, preset_kind="PROMPT_TEMPLATE", preset_id=preset_id, **values))
                    elif (await conn.execute(update(presets).where(where).values(**values))).rowcount != 1:
                        raise HTTPException(404, "预设不存在")
        return {"id": preset_id, **values}

    async def delete_preset(self, owner, skill, preset_id):
        if skill:
            try:
                self.skill_path(owner, preset_id).unlink()
            except FileNotFoundError:
                raise HTTPException(404, "Skill 不存在") from None
            return
        async with self.store.engine.begin() as conn:
            row = await conn.execute(delete(presets).where(
                presets.c.owner_id == owner, presets.c.preset_id == preset_id, presets.c.preset_kind == "PROMPT_TEMPLATE"))
            if not row.rowcount:
                raise HTTPException(404, "预设不存在")

    def skill_context(self, owner, ids):
        result = []
        for item in dict.fromkeys(ids or []):
            skill = self.read_skill(owner, item)
            if not skill or not skill["enabled"]:
                raise HTTPException(400, "选定的 Skill 不可用")
            result.append(f"## {skill['name']}\n{skill['content']}")
            if len(result) == 8:
                break
        return "\n\n".join(result)[:24000]

    def skill_resource(self, owner, arguments, *, read):
        skill_id = arguments.get("skill_id")
        if not isinstance(skill_id, str):
            raise HTTPException(400, "Skill ID 无效")
        skill = self.read_skill(owner, skill_id)
        if not skill or not skill["enabled"]:
            raise HTTPException(404, "Skill 不可用")
        root = self.skill_path(owner, skill_id).parent
        allowed = {"references", "assets", "scripts"}
        if read:
            relative = arguments.get("path")
            if not isinstance(relative, str) or len(relative) > 500 or "\\" in relative or ":" in relative:
                raise HTTPException(400, "Skill 资源路径无效")
            parts = relative.split("/")
            if (len(parts) < 2 or parts[0] not in allowed
                    or any(not part or part.startswith(".") for part in parts)):
                raise HTTPException(400, "Skill 资源路径无效")
            path = safe_path(root, *parts)
            if not path.is_file() or path.stat().st_size > 16000:
                raise HTTPException(404, "Skill 文本资源不存在或超出限制")
            try:
                return {"path": relative, "text": path.read_text(encoding="utf-8")}
            except (ValueError, OSError):
                raise HTTPException(400, "该 Skill 资源不是可读的 UTF-8 文本") from None
        files = []
        for directory in sorted(allowed):
            source = safe_path(root, directory)
            for path in source.rglob("*"):
                if path.is_file() and not path.is_symlink() and path.resolve().is_relative_to(root.resolve()):
                    files.append(path.relative_to(root).as_posix())
                if len(files) >= 100:
                    break
            if len(files) >= 100:
                break
        return {"files": files}

    def session_path(self, owner, scope, chat_id):
        if not visible_id(chat_id):
            raise HTTPException(400, "会话 ID 无效")
        hashed = hashlib.sha256((storage_prefix(owner, scope) + chat_id).encode()).hexdigest()
        return safe_path(self.attachments, owner, hashed)

    def attachment_list(self, owner, scope, chat_id):
        directory = self.session_path(owner, scope, chat_id)
        return sorted(
            (row for item in directory.glob("*") if ID.fullmatch(item.name) and not item.is_symlink()
             if (row := load_json(item / "metadata.json"))), key=lambda row: row["createdAt"],
        )

    async def new_attachment(self, owner, scope, chat_id, file):
        data = await read_upload(file)
        name = upload_name(file.filename)
        async with self.lock:
            if len(self.attachment_list(owner, scope, chat_id)) >= 10:
                raise HTTPException(400, "当前会话附件数量已达上限")
            row = {"id": uuid4().hex, "fileName": name, "size": len(data), "status": "PARSING",
                   "textLength": 0, "error": None, "createdAt": stamp()}
            parent = self.session_path(owner, scope, chat_id)
            target = safe_path(parent, row["id"])
            target.mkdir(parents=True, exist_ok=False)
            (parent / ".private").write_text("session-only")
            (target / "original.bin").write_bytes(data)
            atomic_json(target / "metadata.json", row)
        work = asyncio.create_task(self._parse_attachment(target, row, data))
        self.attachment_jobs.add(work)
        work.add_done_callback(self.attachment_jobs.discard)
        return row

    async def _parse_attachment(self, target, row, data):
        try:
            text = await asyncio.to_thread(parse_document, row["fileName"], data)
        except Exception:
            async with self.lock:
                if (target / "metadata.json").is_file():
                    atomic_json(target / "metadata.json", dict(row, status="FAILED", error="附件解析失败"))
            return
        async with self.lock:
            if (target / "metadata.json").is_file():
                (target / "text.txt").write_text(text, encoding="utf-8")
                atomic_json(target / "metadata.json", dict(row, status="READY", textLength=len(text)))

    def attachment_context(self, owner, scope, chat_id):
        base = self.session_path(owner, scope, chat_id)
        pieces = []
        for row in self.attachment_list(owner, scope, chat_id):
            if row["status"] != "READY":
                continue
            file = safe_path(base, row["id"], "text.txt")
            if file.is_file():
                with file.open(encoding="utf-8") as stream:
                    pieces.append(f"附件 {row['fileName']}\n" + stream.read(6000))
        return "\n\n".join(pieces)[:18000]

    async def credential(self, owner, name):
        tool = name.upper()
        async with self.store.engine.connect() as conn:
            sealed = (await conn.execute(select(credentials.c.ciphertext).where(
                credentials.c.owner_id == owner, credentials.c.tool == tool))).scalar_one_or_none()
        if sealed:
            try:
                key = AESGCM(self.store.cipher.key(create=False))
                return key.decrypt(sealed[:12], sealed[12:], credential_aad(owner, tool)).decode(), "PERSONAL"
            except Exception:
                raise HTTPException(503, "工具凭据无法解密") from None
        default = {"mineru": self.settings.mineru_token, "search": self.settings.search_api_key}.get(name)
        if default and owner == "admin":
            return default.get_secret_value(), "DEVELOPMENT"
        return None, "UNCONFIGURED"


def credential_aad(owner, tool):
    return f"tool-credential\n{owner}\n{tool}".encode()


def upload_name(name):
    value = (name or "").replace("\\", "/").rsplit("/", 1)[-1]
    if not value or len(value) > 180 or any(ord(character) < 32 for character in value):
        raise HTTPException(400, "文件名无效")
    return value


async def read_upload(file):
    try:
        data = await file.read(MAX_UPLOAD + 1)
        if not data or len(data) > MAX_UPLOAD:
            raise HTTPException(413, "文件大小须在 1 字节至 20 MiB 之间")
        return data
    finally:
        await file.close()


Actor = Annotated[Identity, Depends(identify)]
router = APIRouter()


def add_presets(collection, skill):
    async def ls(request: Request, actor: Actor):
        return await request.app.state.resources.list_presets(actor.owner, skill)

    async def create(body: PresetInput, request: Request, actor: Actor):
        return await request.app.state.resources.set_preset(actor.owner, skill, body)

    async def save(preset_id: str, body: PresetInput, request: Request, actor: Actor):
        return await request.app.state.resources.set_preset(actor.owner, skill, body, preset_id)

    async def remove(preset_id: str, request: Request, actor: Actor):
        await request.app.state.resources.delete_preset(actor.owner, skill, preset_id)
        return Response(status_code=204)

    router.add_api_route(collection, ls, methods=["GET"])
    router.add_api_route(collection, create, methods=["POST"], status_code=201)
    router.add_api_route(collection + "/{preset_id}", save, methods=["PUT"])
    router.add_api_route(collection + "/{preset_id}", remove, methods=["DELETE"], status_code=204)


add_presets("/skills", True)
add_presets("/prompt-templates", False)


@router.get("/ai/sessions/{chat_id}/attachments")
async def list_attachments(chat_id: str, request: Request, actor: Actor, spaceId: str | None = None,
                           workspace: bool = True):
    return request.app.state.resources.attachment_list(actor.owner, space_scope(spaceId, workspace), chat_id)


@router.post("/ai/sessions/{chat_id}/attachments", status_code=202)
async def upload_attachment(chat_id: str, request: Request, actor: Actor, file: Annotated[UploadFile, File()],
                            spaceId: str | None = None, workspace: bool = True):
    return await request.app.state.resources.new_attachment(actor.owner, space_scope(spaceId, workspace), chat_id, file)


async def attachment(chat_id, attachment_id, request, actor, space_id, workspace, *, remove):
    if not ID.fullmatch(attachment_id):
        raise HTTPException(404, "附件不存在")
    resource = request.app.state.resources
    folder = safe_path(resource.session_path(actor.owner, space_scope(space_id, workspace), chat_id), attachment_id)
    async with resource.lock:
        row = load_json(folder / "metadata.json")
        if not row:
            raise HTTPException(404, "附件不存在")
        if remove:
            for name in ("metadata.json", "text.txt", "original.bin"):
                (folder / name).unlink(missing_ok=True)
            return Response(status_code=204)
        return Response((folder / "original.bin").read_bytes(), media_type="application/octet-stream",
                        headers={"Content-Disposition": "attachment; filename*=UTF-8''" + quote(row["fileName"], safe=""),
                                 "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"})


@router.get("/ai/sessions/{chat_id}/attachments/{attachment_id}")
async def get_attachment(chat_id: str, attachment_id: str, request: Request, actor: Actor,
                         spaceId: str | None = None, workspace: bool = True):
    return await attachment(chat_id, attachment_id, request, actor, spaceId, workspace, remove=False)


@router.delete("/ai/sessions/{chat_id}/attachments/{attachment_id}", status_code=204)
async def delete_attachment(chat_id: str, attachment_id: str, request: Request, actor: Actor,
                            spaceId: str | None = None, workspace: bool = True):
    return await attachment(chat_id, attachment_id, request, actor, spaceId, workspace, remove=True)


class SecretInput(BaseModel):
    value: SecretStr


@router.get("/tool-settings")
async def tool_settings(request: Request, actor: Actor):
    resource = request.app.state.resources
    return {name: (await resource.credential(actor.owner, name))[1] for name in ("mineru", "search")}


@router.put("/tool-settings/{name}", status_code=204)
async def save_tool(name: Literal["mineru", "search"], body: SecretInput, request: Request, actor: Actor):
    secret = body.value.get_secret_value().strip()
    if not re.fullmatch(r"[!-~]{1,4096}", secret):
        raise HTTPException(400, "工具凭据无效")
    resource = request.app.state.resources
    tool = name.upper()
    import os

    nonce = os.urandom(12)
    cipher = AESGCM(resource.store.cipher.key(create=True))
    value = nonce + cipher.encrypt(nonce, secret.encode(), credential_aad(actor.owner, tool))
    async with resource.lock, resource.store.engine.begin() as conn:
        await conn.execute(delete(credentials).where(credentials.c.owner_id == actor.owner, credentials.c.tool == tool))
        await conn.execute(insert(credentials).values(owner_id=actor.owner, tool=tool, ciphertext=value))
    return Response(status_code=204)


@router.delete("/tool-settings/{name}", status_code=204)
async def delete_tool(name: Literal["mineru", "search"], request: Request, actor: Actor):
    resource = request.app.state.resources
    async with resource.lock, resource.store.engine.begin() as conn:
        await conn.execute(delete(credentials).where(credentials.c.owner_id == actor.owner, credentials.c.tool == name.upper()))
    return Response(status_code=204)

import pytest
from pydantic import SecretStr

from tian_harness.config import Settings


@pytest.fixture
def setup(tmp_path):
    return Settings(
        _env_file=None,
        admin_token=SecretStr("x" * 24),
        mcp_token=SecretStr("r" * 24),
        users={"alice": SecretStr("a" * 24), "bob": SecretStr("b" * 24)},
        database_url=f"sqlite+aiosqlite:///{(tmp_path / 'db.sqlite').as_posix()}",
        data_dir=tmp_path / "runtime",
        knowledge_db=tmp_path / "knowledge.sqlite",
        model_key_file=tmp_path / "storage.key",
        model_allowed_origins=["https://models.test"],
    )

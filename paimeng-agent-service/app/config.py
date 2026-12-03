from pathlib import Path

from pydantic import Field, SecretStr, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict
from sqlalchemy import URL


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=(Path(__file__).resolve().parents[1] / ".env", Path(".env")),
        extra="ignore",
        hide_input_in_errors=True,
    )

    python_pg_host: str = "127.0.0.1"
    python_pg_port: int = 5432
    python_pg_database: str = "paimeng_agent"
    python_pg_user: str = Field(min_length=1)
    python_pg_password: SecretStr
    memory_redis_url: str = "redis://127.0.0.1:6379/1"

    model_base_url: str = Field(min_length=1)
    model_name: str = Field(min_length=1)
    model_api_key: SecretStr
    paimeng_workspace_root: Path | None = None
    paimeng_source_build_root: Path | None = None
    paimeng_npm_build_network: str | None = None
    paimeng_npm_proxy_container: str | None = None
    paimeng_npm_proxy_url: str | None = None
    generation_context_tokens: int = Field(default=16_000, ge=1_000)
    max_tool_calls: int = Field(default=150, ge=1, le=1_000_000)
    internal_api_token: SecretStr
    java_backend_base_url: str = Field(default="http://localhost:8123/api", min_length=1)
    cos_private_client_bucket: str | None = None
    searxng_base_url: str | None = "http://127.0.0.1:8888"
    pexels_api_key: SecretStr | None = None
    external_tool_timeout_seconds: float = Field(default=10.0, gt=0, allow_inf_nan=False)
    web_fetch_max_bytes: int = Field(default=2_000_000, gt=0, le=2_000_000)
    web_fetch_max_chars: int = Field(default=8_000, gt=0, le=8_000)

    @field_validator("searxng_base_url")
    @classmethod
    def normalize_searxng_url(cls, value: str | None) -> str | None:
        return (value or "").strip() or None

    @field_validator("pexels_api_key")
    @classmethod
    def normalize_pexels_key(cls, value: SecretStr | None) -> SecretStr | None:
        if value is None:
            return None
        key = value.get_secret_value().strip()
        return SecretStr(key) if key else None

    @field_validator("python_pg_password", "model_api_key", "internal_api_token")
    @classmethod
    def require_secret(cls, value: SecretStr) -> SecretStr:
        if not value.get_secret_value().strip():
            raise ValueError("配置不能为空")
        return value

    @property
    def postgres_url(self) -> URL:
        return URL.create(
            "postgresql+asyncpg",
            username=self.python_pg_user,
            password=self.python_pg_password.get_secret_value(),
            host=self.python_pg_host,
            port=self.python_pg_port,
            database=self.python_pg_database,
        )

    @property
    def source_build_root(self) -> Path | None:
        if self.paimeng_source_build_root is not None:
            return self.paimeng_source_build_root
        if self.paimeng_workspace_root is not None:
            return self.paimeng_workspace_root / "source_builds"
        return None

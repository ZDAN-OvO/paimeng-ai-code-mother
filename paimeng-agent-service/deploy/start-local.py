import os
from urllib.parse import urlsplit, urlunsplit

from dotenv import load_dotenv


def host_url(value: str) -> str:
    parsed = urlsplit(value)
    if parsed.hostname not in {"localhost", "127.0.0.1", "::1"}:
        return value
    credentials, separator, _ = parsed.netloc.rpartition("@")
    port = f":{parsed.port}" if parsed.port is not None else ""
    authority = f"{credentials}{separator}host.docker.internal{port}"
    return urlunsplit(parsed._replace(netloc=authority))


load_dotenv("/app/.env")
if os.environ.get("PYTHON_PG_HOST", "127.0.0.1") in {"localhost", "127.0.0.1", "::1"}:
    os.environ["PYTHON_PG_HOST"] = "host.docker.internal"

for name, default in {
    "MEMORY_REDIS_URL": "redis://127.0.0.1:6379/1",
    "MODEL_BASE_URL": "",
    "SEARXNG_BASE_URL": "http://127.0.0.1:8080",
}.items():
    os.environ[name] = host_url(os.environ.get(name, default))

os.execv("/app/.venv/bin/python", [
    "/app/.venv/bin/python", "-m", "uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000",
])

import pytest
from pydantic import ValidationError

from app.config import Settings


def test_max_tool_calls_defaults_to_150(settings, monkeypatch):
    monkeypatch.delenv("MAX_TOOL_CALLS", raising=False)
    config = Settings(_env_file=None, **settings.model_dump(exclude={"max_tool_calls"}))
    assert config.max_tool_calls == 150


def test_max_tool_calls_reads_dotenv_and_environment_override(settings, tmp_path, monkeypatch):
    monkeypatch.delenv("MAX_TOOL_CALLS", raising=False)
    monkeypatch.chdir(tmp_path)
    (tmp_path / ".env").write_text("MAX_TOOL_CALLS=37\n", encoding="utf-8")
    values = settings.model_dump(exclude={"max_tool_calls"})

    assert Settings(**values).max_tool_calls == 37

    monkeypatch.setenv("MAX_TOOL_CALLS", "42")
    assert Settings(**values).max_tool_calls == 42


def test_max_tool_calls_rejects_non_positive(settings):
    with pytest.raises(ValidationError, match="max_tool_calls"):
        Settings(_env_file=None, **settings.model_dump() | {"max_tool_calls": 0})


@pytest.mark.parametrize(("environment", "expected"), [(None, 500), ("200", 200), ("500", 500)])
def test_process_limit_reads_new_task_capacity(settings, monkeypatch, environment, expected):
    if environment is None:
        monkeypatch.delenv("MAX_PROCESS_ITEMS", raising=False)
    else:
        monkeypatch.setenv("MAX_PROCESS_ITEMS", environment)
    values = settings.model_dump(exclude={"max_process_items"})
    assert Settings(_env_file=None, **values).max_process_items == expected


@pytest.mark.parametrize("value", ["201", "200.0", "no", "", 500.0, True])
def test_process_limit_rejects_other_values(settings, value):
    with pytest.raises(ValidationError, match="max_process_items"):
        Settings(_env_file=None, **settings.model_dump() | {"max_process_items": value})

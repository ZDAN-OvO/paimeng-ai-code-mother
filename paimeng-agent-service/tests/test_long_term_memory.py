import json

import pytest
from pydantic import ValidationError

from app.agent.long_term_memory import MAX_MEMORY_BYTES, MemoryContext, MemorySnapshot, MemoryUpdates
from app.agent.session_context import _summary_text
from app.api.internal_generation import GenerationBody
from app.tools.sensitive_urls import SensitiveURLs


def _snapshot(mode="enabled"):
    return {
        "mode": mode,
        "app": {"text": "应用规则", "version": 4},
        "userPreference": {"text": "默认中文", "version": 7},
        "userPortrait": {"text": "熟悉 Java", "version": 13},
    }


def _update(text, quote, *operations):
    return json.dumps({"text": text, "sourceQuote": quote, "operations": operations})


def test_write_replaces_only_the_requested_documents_on_their_original_versions():
    context = MemoryContext.model_validate(_snapshot())
    quote = "以后默认日文"
    updates = MemoryUpdates(context, f"{quote}，忘记我的技术背景")

    _, events = updates.stage("updateUserPreference", _update("默认日文", quote, "correct", "compress"))
    assert events == [
        {"region": "userPreference", "operation": "correct"},
        {"region": "userPreference", "operation": "compress"},
    ]
    updates.stage("updateUserPortrait", _update("", "忘记我的技术背景", "forget"))

    assert updates.candidates() == [
        {"region": "userPreference", "text": "默认日文", "version": 7},
        {"region": "userPortrait", "text": "", "version": 13},
    ]
    assert context.userPreference.text == "默认中文"


def test_invalid_replacement_preserves_the_staged_value():
    quote = "以后默认日文"
    updates = MemoryUpdates(MemoryContext.model_validate(_snapshot()), quote)
    updates.stage("updateUserPreference", _update("默认日文", quote, "correct"))

    for text, source, operation in (
        ("无关偏好", "我上周说过的话", "add"),
        ("", quote, "add"),
        ("🦜" * (MAX_MEMORY_BYTES // 4 + 1), quote, "compress"),
        ("-----BEGIN PRIVATE KEY-----", quote, "correct"),
        ("字符\x00", quote, "correct"),
    ):
        with pytest.raises(ValueError):
            updates.stage("updateUserPreference", _update(text, source, operation))
    assert updates.candidates() == [{"region": "userPreference", "text": "默认日文", "version": 7}]


@pytest.mark.parametrize("credential", [
    "api_key=fixture_secret_value",
    "Authorization: Bearer fixture_secret_value",
    "Basic Zml4dHVyZTp1c2Vy",
    "github_" + "pat_" + "1" * 22,
])
def test_memory_and_summary_share_credential_filter(credential):
    quote = "以后默认日文"
    updates = MemoryUpdates(MemoryContext.model_validate(_snapshot()), quote)
    with pytest.raises(ValueError, match="凭据格式"):
        updates.stage("updateUserPreference", _update(credential, quote, "correct"))
    assert _summary_text("字段：" + credential, SensitiveURLs(None)) == "字段：[凭据已隐藏]"


@pytest.mark.parametrize("original", ["默认中文", ""])
def test_restoring_initial_text_withdraws_only_that_region(original):
    snapshot = _snapshot()
    snapshot["userPreference"]["text"] = original
    updates = MemoryUpdates(MemoryContext.model_validate(snapshot), "请处理确认的规则")
    updates.stage("updateUserPreference", _update("默认日文", "确认的规则", "correct"))
    updates.stage("updateAppMemory", _update("应用新规则", "确认的规则", "add"))

    message, events = updates.stage("updateUserPreference", _update(original, "确认的规则", "correct"))

    assert "已撤回暂存变更" in message
    assert events == []
    assert updates.candidates() == [{"region": "app", "version": 4, "text": "应用新规则"}]


def test_internal_wire_snapshot_is_optional_and_validates_individual_regions():
    common = {
        "appId": "123", "userId": "456", "taskId": "9a46c09e-5852-4cb9-a908-52bb8437ca10",
        "codeGenType": "html", "message": "按钮改为圆角",
    }
    assert GenerationBody.model_validate(common).memory is None
    assert GenerationBody.model_validate({**common, "memory": _snapshot("read-only")}).memory.mode == "read-only"
    assert MemorySnapshot(text="a" * MAX_MEMORY_BYTES, version=0).version == 0
    with pytest.raises(ValidationError):
        GenerationBody.model_validate({
            **common, "memory": {**_snapshot(), "userPortrait": {"text": "🦜" * 2000, "version": 0}},
        })

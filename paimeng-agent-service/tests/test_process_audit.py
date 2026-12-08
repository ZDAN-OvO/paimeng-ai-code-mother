import json
from copy import deepcopy

import pytest

from app.agent import process_audit
from app.agent.runner import _Progress
from app.process_record import json_size, validate_process_record


def _tool(item_id, name="searchWeb", *, output="{}", arguments="{}", status="completed"):
    detail = None if name in ("agentMemory", "exit") else {
        "kind": "tool", "toolName": name, "outputFormat": "json" if output is not None else "text",
        "arguments": arguments, "output": output, "truncated": False,
    }
    return {
        "id": item_id, "kind": "tool", "toolName": name, "status": status,
        "hasDetail": detail is not None, "detail": detail,
    }


def _build(item_id, *, status="completed", log="构建输出"):
    return {
        "id": item_id, "kind": "build", "status": status, "hasDetail": True,
        "detail": {"kind": "build", "stage": "build" if log is not None else None, "log": log, "truncated": False},
    }


def test_step_capacity_preserves_audit_and_evicts_fifo_only_on_insert():
    progress = _Progress()
    for i in range(499):
        progress.record_step(_tool(f"tc-{i}"))
    for i in range(3):
        progress.record_step(_tool(f"memory-{i}", "agentMemory"))
    assert list(progress.steps)[-2:] == ["tc-498", "memory-2"]
    updated = _tool("tc-0", status="failed")
    progress.record_step(updated)
    assert next(iter(progress.steps.values())) == updated
    progress.record_step(_tool("tc-499"))
    progress.record_step(_tool("memory-4", "agentMemory"))
    assert list(progress.steps)[-1] == "tc-499" and "memory-4" not in progress.steps
    progress.record_step(_build("bld-1"))
    progress.record_step(_tool("tc-500"))
    progress.record_step(_build("bld-2"))
    assert list(progress.steps)[:1] == ["tc-3"]
    assert list(progress.steps)[-3:] == ["bld-1", "tc-500", "bld-2"]
    assert len(progress.steps) == 500 and progress.truncated


def test_process_budget_cuts_oldest_output_before_arguments(monkeypatch):
    progress = _Progress()
    old = _tool("tc-1", output='{"value":"' + "字" * 2000 + '"}', arguments='"' + "中" * 2500 + '"')
    newer = _tool("tc-2", output='{"value":"第二条"}')
    for item in (old, deepcopy(newer)):
        progress.record_step(item)
    initial = progress.terminal("success").data["processRecord"]
    limit = json_size(initial) - 300
    monkeypatch.setattr(process_audit, "MAX_PROCESS_RECORD_BYTES", limit)
    trimmed = progress.terminal("success").data["processRecord"]
    first, second = trimmed["items"]
    assert trimmed["truncated"] and json_size(trimmed) <= limit
    assert first["detail"]["truncated"] and first["detail"]["outputFormat"] == "text"
    assert first["detail"]["output"].endswith(process_audit.DETAIL_CUT)
    assert first["detail"]["arguments"] == old["detail"]["arguments"]
    assert second == newer
    validate_process_record(trimmed, "success")


def test_process_budget_keeps_search_marker_and_empty_rejected_arguments(monkeypatch):
    progress = _Progress()
    rejected = _tool("tc-1", output="工具参数格式错误", status="failed")
    rejected["detail"]["outputFormat"] = "text"
    row = {"title": "标题", "url": "https://example.test", "snippet": "字" * 250}
    search = _tool("tc-2", output=json.dumps({"untrusted": True, "results": [row, row]}, ensure_ascii=False))
    progress.record_step(rejected)
    progress.record_step(search)
    initial = progress.terminal("success").data["processRecord"]
    limit = json_size(initial) - 300
    monkeypatch.setattr(process_audit, "MAX_PROCESS_RECORD_BYTES", limit)

    trimmed = progress.terminal("success").data["processRecord"]

    assert json_size(trimmed) <= limit
    first, second = trimmed["items"]
    assert first["detail"]["arguments"] == "{}"
    assert second["detail"]["outputFormat"] == "json" and second["detail"]["truncated"]
    assert json.loads(second["detail"]["output"]) == {"untrusted": True, "results": [row]}
    validate_process_record(trimmed, "success")


@pytest.mark.parametrize("field,text", [
    ("arguments", "\\" * 65_536),
    ("output", "😀" * 24_000),
])
def test_process_budget_marker_respects_raw_field_limits(monkeypatch, field, text):
    progress = _Progress()
    progress.truncated = True
    item = _tool("tc-1", output="", arguments="")
    item["detail"].update(outputFormat="text", **{field: text})
    progress.record_step(item)
    initial = progress.terminal("success").data["processRecord"]
    validate_process_record(initial, "success")
    limit = json_size(initial) - 1
    monkeypatch.setattr(process_audit, "MAX_PROCESS_RECORD_BYTES", limit)

    trimmed = progress.terminal("success").data["processRecord"]

    assert json_size(trimmed) <= limit
    detail = trimmed["items"][0]["detail"]
    assert len(detail["arguments"].encode("utf-8")) <= 65_536
    assert len(detail["output"]) <= 24_000
    assert detail[field].endswith(process_audit.DETAIL_CUT)
    validate_process_record(trimmed, "success")


def test_process_budget_drops_metadata_fifo_and_keeps_protected_details(monkeypatch):
    progress = _Progress()
    build = _build("bld-1", log="日志" * 40)
    stopped = _tool("tc-3", output=None, arguments="字" * 200, status="running")
    old = _tool("tc-1", output="{}", arguments="步骤" * 80)
    replies = [{"kind": "reply", "id": f"reply-{i}", "text": "元数据" * 200} for i in range(3)]
    for item in (deepcopy(build), old, *replies, stopped):
        progress.record_step(item)
    limit = 2_000
    monkeypatch.setattr(process_audit, "MAX_PROCESS_RECORD_BYTES", limit)
    trimmed = progress.terminal("cancelled").data["processRecord"]
    remaining = trimmed["items"]
    assert trimmed["truncated"] and json_size(trimmed) <= limit
    assert remaining[0] == build and remaining[-1]["status"] == "cancelled"
    assert remaining[-1]["detail"]["arguments"] == "字" * 200
    assert remaining[-1]["detail"]["output"] is None
    assert "reply-0" not in {item["id"] for item in remaining}
    tiny = next(step for step in remaining if step["id"] == "tc-1")
    assert tiny["detail"]["arguments"] == tiny["detail"]["output"] == ""
    validate_process_record(trimmed, "cancelled")

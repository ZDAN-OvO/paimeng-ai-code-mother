import json

from app.process_record import (
    AUDIT_TOOLS, MAX_PROCESS_RECORD_BYTES, MAX_STEP_TARGET_BYTES, MAX_TOOL_ARGUMENT_BYTES, MAX_TOOL_NAME,
    MAX_TOOL_OUTPUT, MAX_TOOL_PATH_BYTES, compact_json, has_process_detail, json_size,
)
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.tool_output import DETAIL_CUT, ToolResult, clip_bytes, safe_serialized_json, safe_text

DEFAULT_MAX_PROCESS_ITEMS = 500


def step_priority(item: dict) -> int:
    if item["kind"] == "build":
        return 4
    if item.get("hasDetail") is True and item.get("toolName") in AUDIT_TOOLS:
        return 3
    if item.get("toolName") == "agentMemory":
        return 2
    if item["kind"] == "reply":
        return 1
    return 0


def protected_tool_step(step: dict) -> bool:
    return step.get("status") in ("running", "cancelled") and has_process_detail(step)


def tool_metadata(name: str, target: str, urls: SensitiveURLs) -> tuple[str, str, bool]:
    name = safe_text(name, urls)
    clipped_name = len(name) > MAX_TOOL_NAME
    if clipped_name:
        name = name[:MAX_TOOL_NAME - 1] + "…"
    target, clipped_target = clip_bytes(safe_text(target, urls), MAX_STEP_TARGET_BYTES)
    return name, target, clipped_name or clipped_target


def tool_start_detail(name: str, arguments: str, urls: SensitiveURLs, *, truncated: bool) -> dict | None:
    if name not in AUDIT_TOOLS:
        return None
    text, _ = safe_serialized_json(arguments, urls)
    text, clipped = clip_bytes(text, MAX_TOOL_ARGUMENT_BYTES)
    return {
        "kind": "tool", "toolName": name, "arguments": text, "output": None,
        "outputFormat": "text", "truncated": truncated or clipped,
    }


def tool_result_detail(start: dict, arguments: str, result: ToolResult, urls: SensitiveURLs) -> dict:
    detail = {
        **start, "output": result.output, "outputFormat": result.output_format,
        "truncated": start["truncated"] or result.truncated,
    }
    if result.output_format == "code":
        raw = json.loads(arguments)["relativeFilePath"]
        path, clipped = clip_bytes(safe_text(raw, urls), MAX_TOOL_PATH_BYTES)
        detail.update(filePath=path, truncated=detail["truncated"] or clipped)
    return detail


def _fit_detail_text(item: dict, field: str, item_limit: int) -> int:
    detail = item["detail"]
    original = detail[field]
    if field == "output" and detail["toolName"] == "searchWeb" and detail["outputFormat"] == "json":
        payload = json.loads(original)
        if isinstance(payload, dict) and payload.get("untrusted") is True and isinstance(payload.get("results"), list):
            # 每次减少一条结果，保留可解析的资料标记和结果结构。
            results = payload["results"]
            detail["truncated"] = True
            for count in range(len(results) - 1, -1, -1):
                detail["output"] = compact_json({**payload, "results": results[:count]})
                size = json_size(item)
                if size <= item_limit:
                    return size
            return json_size(item)
    detail[field] = ""
    detail["truncated"] = True
    if field == "output" and detail["outputFormat"] == "json":
        detail["outputFormat"] = "text"
    base_size = json_size(item)
    available = item_limit - base_size
    if available < json_size(DETAIL_CUT) - 2:
        return base_size
    low, high = 0, len(original)
    while low < high:
        middle = (low + high + 1) // 2
        candidate = original[:middle] + DETAIL_CUT
        within_field = (
            len(candidate.encode("utf-8")) <= MAX_TOOL_ARGUMENT_BYTES
            if field == "arguments" else len(candidate) <= MAX_TOOL_OUTPUT
        )
        if within_field and json_size(candidate) - 2 <= available:
            low = middle
        else:
            high = middle - 1
    detail[field] = original[:low] + DETAIL_CUT
    return base_size + json_size(detail[field]) - 2


def fit_record_budget(record: dict) -> None:
    items = record["items"]
    if not items:
        return
    sizes = [json_size(item) + 1 for item in items]
    header_size = json_size({**record, "items": []})
    total = header_size - 1 + sum(sizes)
    if total <= MAX_PROCESS_RECORD_BYTES:
        return
    if record.get("truncated") is not True:
        record["truncated"] = True
        total += json_size({**record, "items": []}) - header_size

    for index, item in enumerate(items):
        if item["kind"] != "tool" or not has_process_detail(item) or protected_tool_step(item):
            continue
        for field in ("output", "arguments"):
            value = item["detail"][field]
            if not value or (field == "arguments" and value == "{}"):
                continue
            old_size = sizes[index]
            sizes[index] = _fit_detail_text(item, field, old_size - 1 - (total - MAX_PROCESS_RECORD_BYTES)) + 1
            total += sizes[index] - old_size
            if total <= MAX_PROCESS_RECORD_BYTES:
                return

    dropped = set()
    for index in sorted(range(len(items)), key=lambda i: step_priority(items[i])):
        item = items[index]
        if item["kind"] == "build" or protected_tool_step(item):
            continue
        dropped.add(index)
        total -= sizes[index]
        if total <= MAX_PROCESS_RECORD_BYTES:
            break
    record["items"] = [item for index, item in enumerate(items) if index not in dropped]
    if not record["items"]:
        total += 1
    if total > MAX_PROCESS_RECORD_BYTES:
        raise ValueError("受保护的执行过程步骤超出总容量限制")

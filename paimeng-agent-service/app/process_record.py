import json
import re
from datetime import datetime

MAX_COMMIT_PROCESS_ITEMS = 500
MAX_PROCESS_REPLY = 2000
MAX_STEP_SUMMARY = 500
MAX_TOOL_NAME = 128
MAX_STEP_TARGET_BYTES = 1024
MAX_TOOL_ARGUMENT_BYTES = 65_536
MAX_TOOL_PATH_BYTES = 1024
MAX_TOOL_OUTPUT = 24_000
MAX_AUDIT_BUILD_LOG_BYTES = 204_800
MAX_PROCESS_DETAIL_BYTES = 512 * 1024
MAX_PROCESS_RECORD_BYTES = 8 * 1024 * 1024
STEP_ID_PATTERN = r"^[A-Za-z0-9._:-]{1,128}$"
AUDIT_TOOLS = frozenset({
    "writeFile", "readFile", "modifyFile", "deleteFile", "readDir",
    "searchWeb", "fetchWebPage", "searchImages", "publishImage",
})
BUILD_STAGES = ("install", "build", "workspace", "container")
STEP_STATUSES = ("running", "completed", "failed", "cancelled")
BUILD_RESULT_FIELDS = frozenset({"attempt", "success", "step", "log"})
STEP_FIELDS = {
    "reply": frozenset({"id", "kind", "text", "hasDetail", "detail"}),
    "tool": frozenset({"id", "kind", "label", "toolName", "target", "status", "summary", "hasDetail", "detail"}),
    "build": frozenset({"id", "kind", "label", "attempt", "status", "summary", "hasDetail", "detail"}),
}
RECORD_FIELDS = frozenset({"version", "startedAt", "finishedAt", "durationMs", "outcome", "items", "truncated"})


class InvalidProcessRecord(ValueError):
    pass


def compact_json(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False)


def json_size(value: object) -> int:
    return len(compact_json(value).encode("utf-8"))


def _byte_string(value: object, limit: int) -> bool:
    return isinstance(value, str) and len(value.encode("utf-8")) <= limit


def has_process_detail(step: dict) -> bool:
    detail = step.get("detail")
    kind = step.get("kind")
    if step.get("hasDetail") is not True or not isinstance(detail, dict) or detail.get("kind") != kind:
        return False
    if kind == "build":
        return True
    name = step.get("toolName")
    return kind == "tool" and isinstance(name, str) and name in AUDIT_TOOLS and isinstance(detail.get("arguments"), str)


def strip_process_details(record: dict | None) -> dict | None:
    if record is None or not isinstance(items := record.get("items"), list):
        return record
    return {
        **{key: value for key, value in record.items() if key in RECORD_FIELDS},
        "items": [
            {
                **{key: value for key, value in step.items() if key != "detail" and key in STEP_FIELDS[step["kind"]]},
                "hasDetail": has_process_detail(step),
            }
            for step in items if isinstance(step, dict) and step.get("kind") in ("reply", "tool", "build")
        ],
    }


def validate_process_record(record: dict, status: str) -> None:
    version, duration, items = record.get("version"), record.get("durationMs"), record.get("items")
    if (
        record.keys() - RECORD_FIELDS
        or type(version) is not int or version != 1 or record.get("outcome") != status
        or type(duration) is not int or not 0 <= duration < 2**63
        or not isinstance(items, list) or len(items) > MAX_COMMIT_PROCESS_ITEMS
        or ("truncated" in record and type(record["truncated"]) is not bool)
    ):
        raise InvalidProcessRecord("执行过程与任务终态不一致或超出限制")
    if json_size(record) > MAX_PROCESS_RECORD_BYTES:
        raise InvalidProcessRecord("执行过程超出总容量限制")
    for key in ("startedAt", "finishedAt"):
        value = record.get(key)
        try:
            if not isinstance(value, str) or len(value) > 40 or datetime.fromisoformat(value).tzinfo is None:
                raise ValueError
        except ValueError as exc:
            raise InvalidProcessRecord("执行过程时间必须包含时区") from exc
    ids = set()
    for step in items:
        if not isinstance(step, dict) or step.get("kind") not in ("reply", "tool", "build"):
            raise InvalidProcessRecord("执行过程步骤类型无效")
        kind = step["kind"]
        if step.keys() - STEP_FIELDS[kind]:
            raise InvalidProcessRecord("执行过程步骤存在未知字段")
        item_id = step.get("id")
        if not isinstance(item_id, str) or not item_id.strip() or item_id in ids:
            raise InvalidProcessRecord("执行过程步骤标识无效或重复")
        ids.add(item_id)
        _validate_step_metadata(step)
        validate_step_detail(step)


def _validate_step_metadata(step: dict) -> None:
    kind = step["kind"]
    if kind == "reply":
        text = step.get("text")
        if not isinstance(text, str) or len(text) > MAX_PROCESS_REPLY:
            raise InvalidProcessRecord("执行过程回复无效或超出长度限制")
        return
    for field in ("label", "summary"):
        value = step.get(field)
        if value is not None and (not isinstance(value, str) or len(value) > MAX_STEP_SUMMARY):
            raise InvalidProcessRecord("执行过程摘要无效或超出长度限制")
    status = step.get("status")
    if status is not None and status not in STEP_STATUSES:
        raise InvalidProcessRecord("执行过程状态无效")
    if kind == "build":
        attempt = step.get("attempt")
        if attempt is not None and (type(attempt) is not int or not 0 < attempt < 2**31):
            raise InvalidProcessRecord("执行过程构建次数无效")
        return
    name, target = step.get("toolName"), step.get("target")
    if name is not None and (not isinstance(name, str) or len(name) > MAX_TOOL_NAME):
        raise InvalidProcessRecord("执行过程工具名无效或超出长度限制")
    # 旧生产端按字符截取目标，已有候选继续接受原范围。
    if target is not None:
        valid = _byte_string(target, MAX_STEP_TARGET_BYTES) if "hasDetail" in step else (
            isinstance(target, str) and len(target) <= MAX_STEP_SUMMARY
        )
        if not valid:
            raise InvalidProcessRecord("执行过程目标无效或超出长度限制")


def validate_step_detail(step: dict) -> None:
    if "hasDetail" in step and type(step["hasDetail"]) is not bool:
        raise InvalidProcessRecord("执行过程详情标记无效")
    detail = step.get("detail")
    if detail is None and step.get("hasDetail") is not True:
        return
    if (
        not has_process_detail(step)
        or not re.fullmatch(STEP_ID_PATTERN, step["id"])
        or step.get("status") not in STEP_STATUSES
        or type(detail.get("truncated")) is not bool
    ):
        raise InvalidProcessRecord("执行过程详情无效")
    if step["kind"] == "tool":
        _validate_tool_detail(step, detail)
    else:
        _validate_build_detail(step, detail)
    if json_size(detail) > MAX_PROCESS_DETAIL_BYTES:
        raise InvalidProcessRecord("执行过程单步详情超出容量限制")


def _validate_tool_detail(step: dict, detail: dict) -> None:
    tool = detail.get("toolName")
    output = detail.get("output")
    path = detail.get("filePath")
    output_format = detail.get("outputFormat")
    if (
        not isinstance(tool, str) or tool not in AUDIT_TOOLS or tool != step.get("toolName")
        or not _byte_string(detail.get("arguments"), MAX_TOOL_ARGUMENT_BYTES)
        or "output" not in detail
        or (output is not None and (not isinstance(output, str) or len(output) > MAX_TOOL_OUTPUT))
        or output_format not in ("code", "json", "text")
        or (path is not None and not _byte_string(path, MAX_TOOL_PATH_BYTES))
        or (output_format == "code" and (tool != "readFile" or path is None))
        or (output_format == "json" and tool not in ("searchWeb", "searchImages"))
        or (step["status"] in ("running", "cancelled") and output is not None)
        or detail.keys() - {"kind", "toolName", "arguments", "output", "outputFormat", "filePath", "truncated"}
    ):
        raise InvalidProcessRecord("工具步骤详情字段无效或超出长度限制")
    if output_format == "json":
        try:
            if output is None:
                raise ValueError
            json.loads(output, parse_constant=_reject_json_constant)
        except (ValueError, RecursionError) as exc:
            raise InvalidProcessRecord("工具步骤 JSON 输出无效") from exc


def _reject_json_constant(value: str) -> None:
    raise ValueError(f"不支持的 JSON 常量 {value}")


def _validate_build_detail(step: dict, detail: dict) -> None:
    stage = detail.get("stage")
    log = detail.get("log")
    if (
        detail.keys() != {"kind", "stage", "log", "truncated"}
        or (stage is not None and stage not in BUILD_STAGES)
        or (log is not None and not _byte_string(log, MAX_AUDIT_BUILD_LOG_BYTES))
        or step["status"] == "cancelled"
        or (step["status"] == "running" and (stage is not None or log is not None or detail["truncated"]))
    ):
        raise InvalidProcessRecord("构建步骤详情字段无效或超出长度限制")

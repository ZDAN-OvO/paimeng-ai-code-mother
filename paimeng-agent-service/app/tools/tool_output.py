import json
from dataclasses import dataclass, replace
from typing import Literal

from app.process_record import MAX_TOOL_OUTPUT, compact_json
from app.tools.sensitive_urls import SensitiveURLs, safe_text_end
from app.tools.text_normalization import normalize_text

OUTPUT_CUT = "\n…（输出已截断）"
DETAIL_CUT = "\n…（详情已截断）"
UNSAFE_TAIL = "\n…（未闭合片段已隐藏，输出已截断）"
JSON_TOOLS = frozenset({"searchWeb", "searchImages"})


@dataclass(frozen=True)
class ToolResult:
    output: str
    message: str
    is_error: bool = False
    truncated: bool = False
    output_format: Literal["code", "json", "text"] | None = None


def safe_text(text: str, urls: SensitiveURLs) -> str:
    return urls.redact(normalize_text(text))


def _safe_json(value, urls: SensitiveURLs):
    if isinstance(value, dict):
        return {safe_text(key, urls): _safe_json(item, urls) for key, item in value.items()}
    if isinstance(value, list):
        return [_safe_json(item, urls) for item in value]
    return safe_text(value, urls) if isinstance(value, str) else value


def _invalid_constant(value: str) -> None:
    raise ValueError(f"不支持的 JSON 常量 {value}")


def safe_serialized_json(text: str, urls: SensitiveURLs) -> tuple[str, bool]:
    try:
        value = json.loads(text, parse_constant=_invalid_constant)
        return compact_json(_safe_json(value, urls)), True
    except (ValueError, RecursionError):
        return safe_text(text, urls), False


def clip_chars(text: str, limit: int, *, suffix: str = "") -> tuple[str, bool]:
    if not suffix and len(text) <= limit:
        return text, False
    marker = suffix or OUTPUT_CUT
    if len(marker) > limit:
        marker = "…"
    return text[:limit - len(marker)] + marker, True


def clip_bytes(text: str, limit: int, *, suffix: str = DETAIL_CUT) -> tuple[str, bool]:
    encoded = text.encode("utf-8")
    if len(encoded) <= limit:
        return text, False
    budget = limit - len(suffix.encode("utf-8"))
    return encoded[:budget].decode("utf-8", errors="ignore") + suffix, True


def read_boundary(text: str, *, limited: bool) -> tuple[str, str]:
    # 截断前的每一段都经过规范化，未闭合的尾段不进入脱敏结果。
    normalized = normalize_text(text)
    if not limited:
        return normalized, ""
    end = safe_text_end(normalized)
    return normalized[:end], UNSAFE_TAIL if end != len(normalized) else OUTPUT_CUT


def prepare_tool_output(name: str, result: ToolResult, urls: SensitiveURLs, *, suffix: str = "") -> ToolResult:
    if result.output_format is not None:
        return result
    structured = False
    if (name in JSON_TOOLS or name.startswith("git")) and not result.is_error:
        output, structured = safe_serialized_json(result.output, urls)
    else:
        output = safe_text(result.output, urls)
    output, clipped = clip_chars(output, MAX_TOOL_OUTPUT, suffix=suffix)
    output_format = "text"
    if not result.is_error:
        if name == "readFile":
            output_format = "code"
        elif structured and not clipped:
            output_format = "json"
    return replace(
        result, output=output, message=safe_text(result.message, urls),
        truncated=result.truncated or clipped, output_format=output_format,
    )

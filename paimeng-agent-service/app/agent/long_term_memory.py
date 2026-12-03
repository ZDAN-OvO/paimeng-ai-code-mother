from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator

from app.agent.credential_text import CREDENTIAL_TEXT


MAX_MEMORY_BYTES = 4096
_MEMORY_REGIONS = {
    "updateAppMemory": ("app", "应用长期记忆"),
    "updateUserPreference": ("userPreference", "个人偏好"),
    "updateUserPortrait": ("userPortrait", "用户画像"),
}
MemoryOperation = Literal["add", "correct", "forget", "merge", "compress", "evict"]

MEMORY_TOOL_INSTRUCTIONS = """
长期记忆的当轮快照用于长期默认值和用户画像。会话摘要和近期历史只用于续接当前事项。
快照为空或缺少某项内容时，以本轮要求、现有应用及中性默认值继续。禁止从旧聊天补回长期记忆。
本轮明确要求优先于应用约束，应用约束优先于个人偏好。范围不明时先问适用于当前应用还是跨应用。
若有写工具，应用长期记忆记录日后仍有用且代码或项目文件无法回答的已确认决定、原因或约束。
个人偏好是跨应用的默认做法，用户画像是用户希望后续协作参考的背景。仅在本轮明确表达长期意图时更新。
纠正或忘记时只调整目标内容。新增内容触及容量时，先去重、合并、压缩、清理过期内容，再淘汰低价值内容。
提交目标区域的完整新文本，保留其他有价值的条目，提供本轮请求里的原文作为依据。
禁止保存凭据、短期 URL、源代码、路径、构建日志、工具输出和可从文件查到的状态。
工具接受只表示暂存，最终结果由服务端报告。不要在正文断言已经写入、压缩或忘记。
仅当请求只需聊天、查看或管理记忆、或者确认范围，且无需修改站点或发布素材时，调用 exit 并设置 chatOnly 为 true。
"""


def _memory_text(value: str) -> str:
    try:
        size = len(value.encode("utf-8"))
    except UnicodeError as exc:
        raise ValueError("记忆文本不是有效的 UTF-8") from exc
    if "\x00" in value or size > MAX_MEMORY_BYTES:
        raise ValueError("记忆文本无效或超出容量")
    return value


class MemorySnapshot(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

    text: str = Field(repr=False)
    version: int = Field(ge=0, le=2**63 - 1)

    _validate_text = field_validator("text")(_memory_text)


class MemoryContext(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

    mode: Literal["enabled", "read-only"]
    app: MemorySnapshot
    userPreference: MemorySnapshot
    userPortrait: MemorySnapshot


class _WriteArguments(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)

    text: str = Field(description="该区域更新后的完整文档。清空整个区域时传空字符串。")
    operations: Annotated[list[MemoryOperation], Field(min_length=1, max_length=6)]
    sourceQuote: str = Field(
        min_length=1,
        max_length=1000,
        description="本轮用户请求中可以逐字核对的原文片段，表明长期意图、要求忘记或确认了应用决定。",
    )


MEMORY_TOOL_SCHEMAS = [
    {
        "type": "function",
        "name": name,
        "description": f"更新{label}。超过 {MAX_MEMORY_BYTES} 字节时先合并、压缩并清理过期条目，必要时淘汰低价值内容。",
        "parameters": _WriteArguments.model_json_schema(),
    }
    for name, (_, label) in _MEMORY_REGIONS.items()
]
MEMORY_TOOL_NAMES = frozenset(_MEMORY_REGIONS)


class MemoryUpdates:
    def __init__(self, context: MemoryContext, user_message: str):
        self.context = context
        self.user_message = user_message
        self._documents: dict[str, str] = {}

    def stage(self, tool: str, raw_arguments: str) -> tuple[str, list[dict[str, str]]]:
        region, label = _MEMORY_REGIONS[tool]
        try:
            arguments = _WriteArguments.model_validate_json(raw_arguments)
            text = _memory_text(arguments.text.strip())
        except ValueError:
            message = f"{label}的文本或操作无效。请检查参数，必要时先压缩至 {MAX_MEMORY_BYTES} 字节。"
            raise ValueError(message) from None
        quote = arguments.sourceQuote.strip()
        if not quote or quote not in self.user_message:
            raise ValueError("更新需要本轮用户请求中的原文依据。")
        if CREDENTIAL_TEXT.search(text):
            raise ValueError("记忆文本包含凭据格式，请移除后重试。")
        operations = list(dict.fromkeys(arguments.operations))

        snapshot = getattr(self.context, region)
        previous = self._documents.get(region, snapshot.text)
        if text == previous:
            return f"{label}内容相同。", []
        if text == snapshot.text:
            del self._documents[region]
            return f"{label}已撤回暂存变更。", []
        if not text and not {"forget", "evict"}.intersection(operations):
            raise ValueError("清空该区域时须说明忘记或淘汰操作。")

        self._documents[region] = text
        return f"{label}更新已暂存。", [{"region": region, "operation": operation} for operation in operations]

    def candidates(self) -> list[dict]:
        return [
            {"region": region, "version": getattr(self.context, region).version, "text": text}
            for region, text in self._documents.items()
        ]

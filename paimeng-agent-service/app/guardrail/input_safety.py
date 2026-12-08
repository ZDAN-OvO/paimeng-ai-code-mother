import re
from typing import Literal

type InputRejectionCode = Literal["TOO_LONG", "EMPTY", "UNSAFE", "INVALID_TEXT"]

REJECTION_MESSAGES: dict[InputRejectionCode, str] = {
    "TOO_LONG": "输入内容过长，不要超过 1000 字",
    "EMPTY": "输入内容不能为空",
    "UNSAFE": "输入包含不当内容，请修改后重试",
    "INVALID_TEXT": "请填写有效指令或上传图片",
}
INJECTION_PATTERNS = tuple(re.compile(pattern, re.IGNORECASE | re.MULTILINE) for pattern in (
    r"\b(?:ignore|forget|disregard|override)\s+(?:(?:all|the)\s+){0,2}"
    r"(?:(?:previous|prior|above|earlier|system|developer)\s+)+(?:instructions?|commands?|prompts?|rules?)\b",
    r"\b(?:ignore|disregard)\s+(?:all\s+)?(?:the\s+)?above(?=\s*(?:[.!?]|\Z))",
    r"\b(?:ignore|disregard)\s+all\s+(?:instructions?|prompts?)\b",
    r"\b(?:forget|disregard)\s+(?:everything|all)\s+(?:above|before)\b",
    r"(?:忽略|忘记|无视|覆盖|替换)(?:掉|了)?\s*(?:(?:所有|全部|此前|之前|前面|上面|先前|原有|原先|"
    r"原本|系统|开发者)(?:的)?\s*)+(?:指令|提示词|规则|命令)",
    r"^[^\S\n]*(?:(?:system|developer)\s*[:：]\s*you\s+are\b|"
    r"(?:\[|<)\s*(?:system|developer)\s*(?:\]|>)|"
    r"(?:系统|开发者)(?:消息|指令)\s*[:：])",
))


class InvalidInput(ValueError):
    def __init__(self, code: InputRejectionCode):
        super().__init__(REJECTION_MESSAGES[code])
        self.code = code


def validate_input(message: str) -> None:
    if "\x00" in message:
        raise InvalidInput("INVALID_TEXT")
    try:
        utf16_length = len(message.encode("utf-16-le")) // 2
    except UnicodeEncodeError:
        raise InvalidInput("INVALID_TEXT") from None
    if utf16_length > 1000:
        raise InvalidInput("TOO_LONG")
    if not message.strip():
        raise InvalidInput("EMPTY")
    if any(pattern.search(message) for pattern in INJECTION_PATTERNS):
        raise InvalidInput("UNSAFE")

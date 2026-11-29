import re
from html import unescape
from urllib.parse import unquote

REDACTED = "[私有图片地址已隐藏]"
PRIVATE_IMAGE = re.compile(
    r"/(?:api/)?app/chat/images/[^/\s]+/content\b|(?:^|/)chat-attachments/"
    r"|\bq-(?:sign-algorithm|ak|sign-time|key-time|header-list|url-param-list|signature)=",
    re.IGNORECASE,
)
_URL_TOKEN = re.compile(r"[^\s<>\"'`(){}\[\]]+")
_ESCAPE = re.compile(
    r"\\(?:u\{([\da-f]{1,6})\}|u([\da-f]{4})|x([\da-f]{2})|([\da-f]{1,6})[ \t\r\n\f]?|(/)|\r?\n)",
    re.IGNORECASE | re.ASCII,
)
_ASCII_TOKEN_CHAR = re.compile(r"[!-~\x00-\x1f]")


def _decode_escape(match: re.Match[str]) -> str:
    if match[5]:
        return "/"
    digits = next((group for group in match.groups()[:4] if group is not None), None)
    if digits is None:
        return ""
    codepoint = int(digits, 16)
    return chr(codepoint) if 0 < codepoint <= 0x10FFFF else "\ufffd"


class SensitiveURLs:
    def __init__(self, private_bucket: str | None = None):
        self._host = f"{private_bucket.strip().lower()}.cos." if private_bucket and private_bucket.strip() else None
        self._registered: set[str] = set()

    def register(self, signed_url: str) -> None:
        # 签名刷新后，旧地址及不带查询串的私有对象地址仍需拦截。
        url = signed_url.lower()
        self._registered.update((url, url.split("?", 1)[0]))

    def contains(self, value: str) -> bool:
        for _ in range(8):
            lower = value.lower()
            if (
                PRIVATE_IMAGE.search(value)
                or (self._host and self._host in lower)
                or any(url in lower for url in self._registered)
            ):
                return True
            decoded = _ESCAPE.sub(_decode_escape, unquote(unescape(value)))
            if decoded == value:
                return False
            value = decoded
        # 多层混合编码超过解析上限，保守拦截。
        return True

    def redact(self, text: str) -> str:
        if not self.contains(text):
            return text
        safe = _URL_TOKEN.sub(lambda match: REDACTED if self.contains(match[0]) else match[0], text)
        return REDACTED if self.contains(safe) else safe

    def contains_json(self, value: object) -> bool:
        pending = [value]
        while pending:
            item = pending.pop()
            if isinstance(item, dict):
                pending.extend(item.keys())
                pending.extend(item.values())
            elif isinstance(item, list):
                pending.extend(item)
            elif isinstance(item, str) and self.contains(item):
                return True
        return False

    def redact_json(self, value):
        if isinstance(value, dict):
            # 保留结构字段，去掉以敏感值充当字段名的条目。
            return {key: self.redact_json(item) for key, item in value.items() if not self.contains(key)}
        if isinstance(value, list):
            return [self.redact_json(item) for item in value]
        return self.redact(value) if isinstance(value, str) else value


class SensitiveStream:
    """在发送前合并尚未结束的地址片段。"""

    def __init__(self, urls: SensitiveURLs):
        self.urls = urls
        self.pending: list[str] = []
        self.has_escapes = False

    def push(self, text: str) -> str:
        if not self.pending and not _ASCII_TOKEN_CHAR.search(text):
            return text
        self.has_escapes |= any(char in text for char in "%&\\")
        if not self.has_escapes:
            # 原始空白可以结束 URL。带转义时继续累积，因为 CSS 转义可能消费空白。
            end = next((i + 1 for i in range(len(text) - 1, -1, -1) if text[i].isspace()), 0)
            if end:
                self.pending.append(text[:end])
                safe = self.finish()
                if end < len(text):
                    self.pending.append(text[end:])
                return safe
        self.pending.append(text)
        return ""

    def finish(self) -> str:
        safe = self.urls.redact("".join(self.pending))
        self.pending.clear()
        self.has_escapes = False
        return safe

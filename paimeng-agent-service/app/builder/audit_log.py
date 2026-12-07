import codecs
import re

from app.process_record import MAX_AUDIT_BUILD_LOG_BYTES
from app.tools.sensitive_urls import SensitiveURLs, has_text_escapes, safe_text_end
from app.tools.text_normalization import TextNormalizer
from app.tools.tool_output import UNSAFE_TAIL

LOG_CUT = "\n…（构建日志已截断）…\n"
MAX_PENDING_CHARS = 1024 * 1024
_WHITESPACE = re.compile(r"\s")


class BuildAuditLog:
    """仅暂存未闭合文本和已脱敏的首尾构建日志。"""

    def __init__(self, urls: SensitiveURLs):
        self.urls = urls
        self.stage = "workspace"
        self.truncated = False
        self.failure_recorded = False
        self._exception: Exception | None = None
        self._decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
        self._normalizer = TextNormalizer()
        self._pending: list[str] = []
        self._pending_size = 0
        self._discarding = False
        self._discard_until_command = False
        self._head = bytearray()
        self._tail = b""
        self._size = 0
        self._head_limit = (MAX_AUDIT_BUILD_LOG_BYTES - len(LOG_CUT.encode("utf-8"))) // 2
        self._tail_limit = MAX_AUDIT_BUILD_LOG_BYTES - len(LOG_CUT.encode("utf-8")) - self._head_limit

    def push(self, chunk: bytes) -> None:
        self._push_text(self._normalizer.push(self._decoder.decode(chunk)))

    def _push_text(self, text: str) -> None:
        if self._discarding:
            # 丢失经过多层编码的起始部分后，不能确认后续空白是否仍在同一转义序列内。
            if self._discard_until_command:
                return
            boundary = _WHITESPACE.search(text)
            if boundary is None:
                self._discard_until_command = has_text_escapes(text)
                return
            if has_text_escapes(text[:boundary.end()]):
                self._discard_until_command = True
                return
            self._discarding = False
            text = text[boundary.end():]
        self._pending.append(text)
        self._pending_size += len(text)
        if any(char.isspace() for char in text):
            pending = "".join(self._pending)
            if end := safe_text_end(pending):
                self._save(self.urls.redact(pending[:end]))
                self._pending = [pending[end:]]
                self._pending_size = len(pending) - end
        if self._pending_size > MAX_PENDING_CHARS:
            self._discard_until_command = any(has_text_escapes(part) for part in self._pending)
            self._pending.clear()
            self._pending_size = 0
            self._discarding = True
            self.truncated = True
            self._save(UNSAFE_TAIL + "\n")

    def _save(self, safe: str) -> None:
        encoded = safe.encode("utf-8")
        self._head.extend(encoded[:MAX_AUDIT_BUILD_LOG_BYTES - len(self._head)])
        self._tail = (self._tail + encoded[-self._tail_limit:])[-self._tail_limit:]
        self._size += len(encoded)

    def _finish_stream(self, *, interrupted: bool = False) -> None:
        self._push_text(self._normalizer.push(self._decoder.decode(b"", final=True)) + self._normalizer.finish())
        if self._pending:
            if interrupted and self._pending_size:
                self._save(UNSAFE_TAIL + "\n")
                self.truncated = True
            else:
                self._save(self.urls.redact("".join(self._pending)))
            self._pending.clear()
            self._pending_size = 0
        self._discarding = False
        self._discard_until_command = False
        self._decoder.reset()

    def command_boundary(self, *, interrupted: bool = False) -> None:
        self._finish_stream(interrupted=interrupted)
        if self._size and not self._tail.endswith(b"\n"):
            self._save("\n")

    def failure(self, stage: str, reason: str, *, interrupted: bool = False) -> None:
        self.stage = stage
        self.failure_recorded = True
        self.command_boundary(interrupted=interrupted)
        self._save(self.urls.redact(self._normalizer.push(f"[{stage}] {reason}\n") + self._normalizer.finish()))

    def exception(self, error: Exception, *, stage: str | None = None) -> None:
        if self._exception is error:
            return
        self._exception = error
        self.failure(stage or self.stage, str(error) or type(error).__name__, interrupted=True)

    def detail(self, stage: str) -> dict:
        self._finish_stream()
        if self._size > MAX_AUDIT_BUILD_LOG_BYTES:
            self.truncated = True
            head = self._head[:self._head_limit].decode("utf-8", errors="ignore")
            tail = self._tail.decode("utf-8", errors="ignore")
            text = head + LOG_CUT + tail
        else:
            text = self._head.decode("utf-8")
        return {"kind": "build", "stage": stage, "log": text, "truncated": self.truncated}

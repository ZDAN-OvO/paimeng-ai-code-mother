import re

_CONTROLS = re.compile(r"[\x00-\x08\x0b-\x1f\x7f-\x9f]")
_STRINGS = "]PX^_"
_C1_STRINGS = "\x90\x98\x9d\x9e\x9f"
_VISIBLE = {
    code: chr(0x2400 + code) for code in range(32) if code not in (9, 10)
}
_VISIBLE[127] = "\u2421"


class TextNormalizer:
    """跨分片识别 ANSI 控制序列，普通文本保留换行与制表符。"""

    def __init__(self):
        self.state = ""
        self.osc = False

    def push(self, text: str) -> str:
        if not self.state and not _CONTROLS.search(text):
            return text
        out = []
        for char in text:
            state = self.state
            if state == "string":
                if char == "\x9c" or (self.osc and char == "\x07"):
                    self.state = ""
                elif char == "\x1b":
                    self.state = "string_escape"
                continue
            if state == "string_escape":
                self.state = "" if char == "\\" else "string"
                continue
            if state == "escape":
                if char in _STRINGS:
                    self.state, self.osc = "string", char == "]"
                    continue
                if char == "[":
                    self.state = "csi"
                    continue
                if " " <= char <= "/":
                    self.state = "intermediate"
                    continue
                self.state = ""
                if "0" <= char <= "~":
                    continue
                # 单独的 ESC 是控制字符，仍保留可见占位。
                out.append("\u241b")
            elif state in ("csi", "intermediate"):
                if " " <= char <= ("?" if state == "csi" else "/"):
                    continue
                self.state = ""
                if ("@" if state == "csi" else "0") <= char <= "~":
                    continue
            if char == "\x1b":
                self.state = "escape"
            elif char == "\x9b":
                self.state = "csi"
            elif char in _C1_STRINGS:
                self.state, self.osc = "string", char == "\x9d"
            else:
                code = ord(char)
                out.append(_VISIBLE.get(code, "\ufffd" if 128 <= code <= 159 or 0xD800 <= code <= 0xDFFF else char))
        return "".join(out)

    def finish(self) -> str:
        visible = "\u241b" if self.state == "escape" else ""
        self.state = ""
        return visible


def normalize_text(text: str) -> str:
    if not _CONTROLS.search(text):
        # 模型和外部 JSON 可携带未配对的代理项，PostgreSQL 不接受。
        return re.sub(r"[\ud800-\udfff]", "\ufffd", text)
    normalizer = TextNormalizer()
    return normalizer.push(text) + normalizer.finish()

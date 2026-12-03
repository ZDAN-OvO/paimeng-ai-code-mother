import re


CREDENTIAL_TEXT = re.compile(
    r"-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?(?:-----END [A-Z ]*PRIVATE KEY-----|\Z)"
    r"|\b(?:Bearer|Basic)\s+[A-Za-z0-9_+./=~-]{6,}"
    r"|\b(?:api[_-]?key|access[_-]?token|client[_-]?secret|password|authorization|token)"
    r"[\"']?\s*[:=]\s*(?:(?:Bearer|Basic)\s+[A-Za-z0-9_+./=~-]{6,}|\"[^\"\n]*\"|'[^'\n]*'|[^\s,;]+)"
    r"|(?<=://)[^/@\s:]+:[^/@\s]+@"
    r"|\b(?:sk-(?:proj-)?|gh[pousr]_|github_pat_)[A-Za-z0-9_-]{12,}",
    re.IGNORECASE,
)

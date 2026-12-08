from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import unquote

from app.routing.type_router import CodeGenType
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.workspace_paths import workspace_entries
from app.tools.workspace_tools import WorkspaceError, resolve_safe_path

TEXT_SUFFIXES = frozenset({
    ".html", ".htm", ".css", ".js", ".mjs", ".cjs", ".jsx", ".ts", ".tsx", ".vue",
    ".json", ".map", ".webmanifest", ".svg", ".xml", ".txt", ".md", ".csv",
    ".yaml", ".yml", ".scss", ".sass", ".less",
})


class _AssetReferences(HTMLParser):
    def __init__(self):
        super().__init__()
        self.files: set[str] = set()

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        attribute = {"link": "href", "script": "src"}.get(tag)
        if not attribute:
            return
        value = (dict(attrs).get(attribute) or "").strip()
        if value.lower().startswith(("http://", "https://", "//", "data:", "#")):
            return
        path = unquote(value.split("#", 1)[0].split("?", 1)[0])
        if path:
            self.files.add(path)


def _text_paths(workspace: Path, excluded_directories: frozenset[str]):
    for directory, folders, names in workspace.walk(follow_symlinks=False):
        folders[:] = [
            name for name in folders
            if name.lower() not in excluded_directories and not (directory / name).is_junction()
        ]
        yield from (directory / name for name in names)


def validate_public_assets(
    workspace: Path, private_bucket: str | None = None, *,
    sensitive_urls: SensitiveURLs | None = None, excluded_directories: frozenset[str] = frozenset(),
    source: bool = False, vue: bool = False, artifact: bool = False,
) -> None:
    urls = sensitive_urls or SensitiveURLs(private_bucket)
    paths = (
        (path for _, path, _ in workspace_entries(workspace, source=source, vue=vue))
        if source or artifact else _text_paths(workspace, excluded_directories)
    )
    for path in paths:
        if path.suffix.lower() not in TEXT_SUFFIXES or not path.is_file():
            continue
        content = path.read_text(encoding="utf-8", errors="replace")
        if urls.contains(content):
            raise WorkspaceError("产物含私有图片地址或 COS 签名，请移除后重试")


def validate_static(
    workspace: Path, mode: CodeGenType, private_bucket: str | None = None, *,
    sensitive_urls: SensitiveURLs | None = None, source: bool = False,
) -> None:
    index = resolve_safe_path(workspace, "index.html")
    if not index.is_file():
        raise WorkspaceError("请生成根目录的 index.html")
    try:
        html = index.read_text(encoding="utf-8")
    except UnicodeError as exc:
        raise WorkspaceError("index.html 必须使用 UTF-8 编码") from exc
    if not html.strip():
        raise WorkspaceError("index.html 不能为空")
    validate_public_assets(workspace, private_bucket, sensitive_urls=sensitive_urls, source=source)
    if mode == "multi_file":
        references = _AssetReferences()
        references.feed(html)
        references.close()
        missing = [path for path in sorted(references.files) if not resolve_safe_path(workspace, path).is_file()]
        if missing:
            details = "、".join(missing)[:500]
            raise WorkspaceError(f"页面引用的文件缺失：{details}")

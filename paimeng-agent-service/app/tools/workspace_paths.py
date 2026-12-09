import hashlib
import ntpath
import os
import stat
from collections.abc import Iterator
from pathlib import Path
from unicodedata import normalize


class WorkspaceError(ValueError):
    pass


PRIVATE_NAMES = frozenset({".npmrc", ".netrc", ".git-credentials", ".ssh", ".aws", ".envrc"})
GENERATED_NAMES = frozenset({"node_modules", "dist"})


def private_name(name: str) -> bool:
    name = name.casefold()
    return name in PRIVATE_NAMES or name == ".env" or name.startswith(".env.")


def safe_parts(relative: str) -> tuple[str, ...]:
    parts = tuple(relative.split("/"))
    if any(
        part in ("", ".", "..") or "\\" in part or ntpath.isreserved(part)
        or any(ord(char) < 32 or ord(char) == 127 for char in part)
        or normalize("NFC", part) != part
        for part in parts
    ):
        raise WorkspaceError("路径必须是规范的相对 POSIX 路径")
    try:
        relative.encode("utf-8")
    except UnicodeError:
        raise WorkspaceError("路径必须使用 UTF-8") from None
    return parts


def source_path(relative: str, *, vue: bool) -> bool:
    parts = safe_parts(relative)
    return not any(p.casefold() == ".git" or private_name(p) for p in parts) and not (
        vue and parts[0].casefold() in GENERATED_NAMES
    )


def checked_info(path: Path, *, regular_only: bool = False) -> os.stat_result:
    info = path.lstat()
    if path.is_junction() or stat.S_ISLNK(info.st_mode):
        raise WorkspaceError("工作区包含符号链接或目录联接")
    if stat.S_ISREG(info.st_mode) and info.st_nlink == 1:
        return info
    if not regular_only and stat.S_ISDIR(info.st_mode):
        return info
    raise WorkspaceError("工作区包含硬链接或不支持的文件类型")


def workspace_entries(root: Path, *, source: bool = False, vue: bool = False) -> Iterator[tuple[str, Path, int]]:
    if not stat.S_ISDIR(checked_info(root).st_mode):
        raise WorkspaceError("工作区根必须是普通目录")
    pending = [root]
    while pending:
        directory = pending.pop()
        aliases = set()
        for entry in directory.iterdir():
            if source and directory == root and (
                entry.name == ".git" or vue and entry.name in GENERATED_NAMES
            ):
                continue
            relative = entry.relative_to(root).as_posix()
            safe_parts(relative)
            alias = entry.name.casefold()
            if alias in aliases or alias == ".git":
                if not source and alias != ".git":
                    raise WorkspaceError("工作区包含大小写冲突的路径")
                raise WorkspaceError("工作区包含不允许的 Git 元数据路径或路径别名")
            aliases.add(alias)
            info = checked_info(entry)
            if private_name(entry.name):
                if source:
                    continue
                raise WorkspaceError("构建产物包含私密路径")
            if stat.S_ISDIR(info.st_mode):
                pending.append(entry)
            else:
                yield relative, entry, info.st_mode


def artifact_digest(root: Path) -> str:
    entries = sorted(workspace_entries(root), key=lambda entry: entry[0].encode("utf-8"))
    index = root / "index.html"
    if not index.is_file() or not index.stat().st_size:
        raise WorkspaceError("构建没有生成非空的 dist/index.html")
    result = hashlib.sha256()
    for relative, path, _ in entries:
        with path.open("rb") as file:
            digest = hashlib.file_digest(file, "sha256").hexdigest()
        result.update(f"{digest}\t{relative}\n".encode())
    return result.hexdigest()

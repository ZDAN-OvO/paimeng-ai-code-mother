"""用隔离的固定构建验证旧 Vue 副本，不连接 Java、PG、Redis 或 COS。"""

import argparse
import asyncio
from dataclasses import dataclass
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import stat
import sys
from tempfile import TemporaryDirectory
from uuid import uuid4

from app.builder.fixed_build import MAX_LOCKFILE_BYTES, collect_build_artifact
from app.builder.fixed_npm import FixedBuildError, NpmProxySettings, build_vue, normalize_lockfile
from app.builder.npm_builder import NODE_IMAGE, stop_build_containers
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.workspace_tools import WorkspaceError

_GENERATED = {"node_modules", "dist", ".cache", ".vite"}
# 与 Java SourcePaths 对齐：只有上述真实生成目录可以被跳过，其他受保护路径拒绝导入。
_EXCLUDED = {
    ".git", ".gitmodules", ".svn", ".hg", "target", "build", ".next", ".nuxt", ".output", "coverage",
    "__pycache__", ".ds_store", "thumbs.db", ".gitconfig", ".git-credentials", ".netrc", ".pypirc",
    ".aws", ".ssh", ".docker", "credentials.json", "id_rsa", "id_ed25519", *_GENERATED,
}
_INVALID_NAME = re.compile(r'[\x00-\x1f\x7f-\x9f<>:"|?*\\]|^(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\.|$)', re.I)
_INLINE_CREDENTIAL = re.compile(
    r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"
    r"|\b(?:sk-(?:proj-)?|gh[pousr]_|github_pat_)[A-Za-z0-9_-]{12,}"
    r"|\b(?:Bearer|Basic)\s+[A-Za-z0-9_+./=~-]{12,}"
    r"|\b(?:api[_-]?key|access[_-]?token|client[_-]?secret|password|secret[_-]?key)"
    r"[\"']?\s*[:=]\s*(?:\"[^\"\r\n]{6,}\"|'[^'\r\n]{6,}')"
    r"|://[^/\s:@]+:[^/\s@]+@|\b_auth(?:Token)?\s*=", re.I,
)
_LOCKFILE = "package-lock.json"


@dataclass(frozen=True)
class ProxyEnvironment:
    paimeng_npm_build_network: str | None
    paimeng_npm_proxy_container: str | None
    paimeng_npm_proxy_url: str | None


def _checked_directory(path: Path) -> Path:
    path = path.absolute()
    if ".." in path.parts or any(
        not stat.S_ISDIR(parent.lstat().st_mode) or parent.is_junction()
        for parent in (*reversed(path.parents), path)
    ):
        raise FixedBuildError("LEGACY_VUE_UNSAFE_DIRECTORY")
    return path


def _valid_source_name(name: str) -> bool:
    lower = name.lower()
    return (lower not in _EXCLUDED and not _INVALID_NAME.search(name) and not name.endswith((".", " "))
            and not lower.startswith((".env", ".paimeng-", ".git~"))
            and not lower.endswith((".pem", ".key", ".p12", ".pfx", ".jks")))


def _raise_walk_error(error: OSError) -> None:
    raise error


def _walk(path: Path):
    if os.name == "posix":
        yield from os.fwalk(path, onerror=_raise_walk_error, follow_symlinks=False)
    else:
        for directory, folders, files in os.walk(path, onerror=_raise_walk_error, followlinks=False):
            yield directory, folders, files, None


def _entry_info(path: Path, directory_fd: int | None) -> os.stat_result:
    if directory_fd is not None:
        return os.stat(path.name, dir_fd=directory_fd, follow_symlinks=False)
    if path.is_junction():
        raise FixedBuildError("LEGACY_VUE_UNSAFE_ENTRY")
    return path.lstat()


def _same_file(left: os.stat_result, right: os.stat_result) -> bool:
    return (left.st_dev, left.st_ino, left.st_mode, left.st_nlink, left.st_mtime_ns, left.st_size) == (
        right.st_dev, right.st_ino, right.st_mode, right.st_nlink, right.st_mtime_ns, right.st_size,
    )


def _read(path: Path, directory_fd: int | None, info: os.stat_result, limit: int) -> bytes:
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        raise FixedBuildError("LEGACY_VUE_UNSAFE_ENTRY")
    if info.st_size > limit:
        raise FixedBuildError("LEGACY_VUE_FILE_TOO_LARGE")
    flags = os.O_RDONLY | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    descriptor = os.open(path.name if directory_fd is not None else path, flags, dir_fd=directory_fd)
    with os.fdopen(descriptor, "rb") as file:
        if not _same_file(info, os.fstat(file.fileno())):
            raise FixedBuildError("LEGACY_VUE_SOURCE_CHANGED")
        data = file.read(limit + 1)
        if len(data) != info.st_size or not _same_file(info, _entry_info(path, directory_fd)):
            raise FixedBuildError("LEGACY_VUE_SOURCE_CHANGED")
    return data


def _fingerprints(root: Path, *, copy_to: Path | None = None, source: bool = False,
                  private_bucket: str | None = None) -> dict[str, str]:
    entries: dict[str, str] = {}
    total = inspected = 0
    urls = SensitiveURLs(private_bucket)
    # 源码还须满足版本历史备份的单文件上限，不能导入后才发现不可备份。
    max_file = 4 * 1024 * 1024 if source else 16 * 1024 * 1024
    if copy_to is not None:
        copy_to.mkdir()
    for folder, dirs, files, directory_fd in _walk(root):
        folder = Path(folder)
        relative = folder.relative_to(root)
        if len(relative.parts) > 32:
            raise FixedBuildError("LEGACY_VUE_TREE_TOO_LARGE")
        for name in [*dirs, *files]:
            entry = folder / name
            info = _entry_info(entry, directory_fd)
            if stat.S_ISDIR(info.st_mode) and name in dirs:
                if source and name.lower() in _GENERATED:
                    dirs.remove(name)
                    continue
            elif name in dirs or not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
                raise FixedBuildError("LEGACY_VUE_UNSAFE_ENTRY")
            path = relative / name
            if (not _valid_source_name(name) or _INLINE_CREDENTIAL.search(path.as_posix())
                    or urls.contains(path.as_posix())):
                raise FixedBuildError("LEGACY_VUE_PROTECTED_PATH")
            inspected += 1
            if inspected > 10_000:
                raise FixedBuildError("LEGACY_VUE_TREE_TOO_LARGE")
            if name in files:
                data = _read(entry, directory_fd, info, max_file)
                total += len(data)
                if total > 64 * 1024 * 1024:
                    raise FixedBuildError("LEGACY_VUE_TREE_TOO_LARGE")
                text = data.decode("utf-8", errors="replace")
                if _INLINE_CREDENTIAL.search(text) or urls.contains(text):
                    raise FixedBuildError("LEGACY_VUE_PROTECTED_CONTENT")
                entries[path.as_posix()] = sha256(data).hexdigest()
                if copy_to is not None:
                    # Git 不记录空目录，预验证也不把空目录带进构建输入。
                    target = copy_to / path
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(data)
    return entries


def _allow_container_user(workspace: Path) -> None:
    if os.name == "posix" and os.geteuid() == 0:
        # Docker 仅挂载当前副本，它不需要读取证据目录或原源码卷。
        for entry in (workspace, *workspace.rglob("*")):
            os.chown(entry, 1000, 1000)


def _write_evidence(path: Path, data: bytes) -> None:
    with path.open("xb") as file:
        file.write(data)
        file.flush()
        os.fsync(file.fileno())


def _sync_directory(path: Path) -> None:
    if os.name == "posix":
        fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


async def prepare_legacy_vue(app_id: str, source: Path, output: Path, settings: NpmProxySettings,
                             private_bucket: str | None = None) -> dict:
    if not re.fullmatch(r"[1-9][0-9]{0,18}", app_id) or int(app_id) > (1 << 63) - 1:
        raise FixedBuildError("LEGACY_VUE_INVALID_APP_ID")
    source = _checked_directory(source)
    output = output.absolute()
    parent = _checked_directory(output.parent)
    if (output.name != app_id or output.is_relative_to(source) or source.is_relative_to(output)
            or os.path.lexists(output) or (os.name == "posix" and parent.stat().st_mode & 0o022)):
        raise FixedBuildError("LEGACY_VUE_UNSAFE_OUTPUT")
    identifiers = []

    async def mark_container_use() -> None:
        return None

    with TemporaryDirectory(prefix=".legacy-vue-", dir=parent) as temporary:
        scratch = Path(temporary)
        work = scratch / "build"
        source_files = _fingerprints(source, copy_to=work, source=True, private_bucket=private_bucket)
        if "package.json" not in source_files:
            raise FixedBuildError("NPM_PACKAGE_INVALID")
        try:
            if _LOCKFILE not in source_files:
                prepare = scratch / "prepare"
                if _fingerprints(source, copy_to=prepare, source=True, private_bucket=private_bucket) != source_files:
                    raise FixedBuildError("LEGACY_VUE_SOURCE_CHANGED")
                _allow_container_user(prepare)
                identifiers.append(uuid4())
                lock = await build_vue(prepare, identifiers[-1], "prepare", None, settings, mark_container_use)
            else:
                lock = work / _LOCKFILE
                await normalize_lockfile(lock, settings)
            lock_bytes = _read(lock, None, _entry_info(lock, None), MAX_LOCKFILE_BYTES)
            lock_digest = sha256(lock_bytes).hexdigest()
            if _LOCKFILE not in source_files:
                (work / _LOCKFILE).write_bytes(lock_bytes)
            build_input = {**source_files, _LOCKFILE: lock_digest}
            if _fingerprints(work, source=True, private_bucket=private_bucket) != build_input:
                raise FixedBuildError("LEGACY_VUE_SOURCE_CHANGED")
            _allow_container_user(work)
            identifiers.append(uuid4())
            dist = await build_vue(work, identifiers[-1], "build", lock_digest, settings, mark_container_use)
            artifacts = scratch / "checked-dist"
            collect_build_artifact(dist, artifacts, "vue_project", private_bucket)
            artifact_files = _fingerprints(artifacts, private_bucket=private_bucket)
        finally:
            for build_id in identifiers:
                if not await stop_build_containers(build_id):
                    raise FixedBuildError("LEGACY_VUE_CONTAINER_STOP_UNCONFIRMED")
        if _fingerprints(source, source=True, private_bucket=private_bucket) != source_files:
            raise FixedBuildError("LEGACY_VUE_SOURCE_CHANGED")
        manifest = {
            "version": 1, "appId": app_id, "sourceFiles": source_files, "lockSha256": lock_digest,
            "buildInputFiles": build_input, "buildArtifactFiles": artifact_files, "image": NODE_IMAGE,
        }
        staged = scratch / "evidence"
        staged.mkdir(mode=0o700)
        _write_evidence(staged / _LOCKFILE, lock_bytes)
        _write_evidence(staged / "manifest.json", (json.dumps(manifest, sort_keys=True, ensure_ascii=False) + "\n").encode())
        _sync_directory(staged)
        staged.rename(output)
        _sync_directory(parent)
        return manifest


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--app-id", required=True)
    parser.add_argument("--source", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    settings = ProxyEnvironment(
        os.getenv("PAIMENG_NPM_BUILD_NETWORK"), os.getenv("PAIMENG_NPM_PROXY_CONTAINER"), os.getenv("PAIMENG_NPM_PROXY_URL"),
    )
    try:
        manifest = asyncio.run(prepare_legacy_vue(
            args.app_id, args.source, args.output, settings, os.getenv("COS_PRIVATE_CLIENT_BUCKET"),
        ))
    except (FixedBuildError, WorkspaceError, OSError, ValueError) as error:
        code = error.code if isinstance(error, FixedBuildError) else type(error).__name__
        print(f"旧 Vue 预验证失败：{code}", file=sys.stderr)
        return 1
    print(json.dumps({"result": "verified", "appId": args.app_id, "lockSha256": manifest["lockSha256"], "image": NODE_IMAGE}))
    return 0


if __name__ == "__main__":
    sys.exit(main())

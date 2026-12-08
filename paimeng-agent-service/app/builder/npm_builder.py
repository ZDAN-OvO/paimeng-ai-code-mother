import asyncio
import csv
import hashlib
import io
import logging
import os
import re
import shutil
import stat
from collections import deque
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path, PureWindowsPath
from time import monotonic
from typing import Protocol
from uuid import UUID, uuid4

from anyio import CancelScope

from app.builder.audit_log import BuildAuditLog
from app.builder.direct_mounts import bind, prepare
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.workspace_paths import artifact_digest
from app.tools.workspace_tools import WorkspaceError, resolve_safe_path, scan_workspace

logger = logging.getLogger(__name__)
NODE_IMAGE = "node:22.22.0-bookworm-slim@sha256:dd9d21971ec4395903fa6143c2b9267d048ae01ca6d3ea96f16cb30df6187d94"
NODE_UID = 1000
NODE_GID = 1000
INSTALL_TIMEOUT = 300
BUILD_TIMEOUT = 180
MAX_BUILD_LOG = 4000
MAX_LOG_LINE_BYTES = 8192
ERROR_LINE = re.compile(r"\b(error|failed|cannot|exception|enoent|npm err)\b", re.IGNORECASE)
PROXY_VARIABLES = ("HTTP_PROXY", "HTTPS_PROXY", "FTP_PROXY", "NO_PROXY", "ALL_PROXY")
TASK_LABEL = "paimeng.task_id"
SOURCE_GUARD = Path(__file__).with_name("source_guard.mjs").read_text(encoding="utf-8")


@dataclass(frozen=True)
class BuildResult:
    success: bool
    step: str
    log: str = ""


class _CommandLog:
    def __init__(self, sensitive_urls: SensitiveURLs | None = None):
        self.sensitive_urls = sensitive_urls or SensitiveURLs()
        self.partial = b""
        self.skipping_long_line = False
        self.tail: deque[str] = deque(maxlen=36)
        self.errors: deque[str] = deque(maxlen=20)

    def _line(self, encoded: bytes) -> None:
        text = encoded.decode("utf-8", errors="replace").replace("\x00", "").strip()
        line = self.sensitive_urls.redact(text)[:1000]
        if not line:
            return
        if ERROR_LINE.search(line):
            self.errors.extend([*list(self.tail)[-2:], line])
        self.tail.append(line)

    def push(self, chunk: bytes) -> None:
        if self.skipping_long_line:
            _, separator, chunk = chunk.partition(b"\n")
            if not separator:
                return
            self.skipping_long_line = False
        *lines, self.partial = (self.partial + chunk).split(b"\n")
        for line in lines:
            if len(line) <= MAX_LOG_LINE_BYTES:
                self._line(line)
        if len(self.partial) > MAX_LOG_LINE_BYTES:
            # 不截取超长行的任意一端，以免地址与用于识别它的前缀分离。
            self.partial = b""
            self.skipping_long_line = True

    def excerpt(self) -> str:
        self._line(self.partial)
        self.partial = b""
        tail = "\n".join(self.tail)
        if not self.errors:
            return tail[-MAX_BUILD_LOG:]
        errors = "\n".join(dict.fromkeys(self.errors))
        return (errors[-3000:] + "\n…\n" + tail[-990:]).strip()


class _ChunkSink(Protocol):
    def push(self, chunk: bytes) -> None: ...


class _BuildCommandOutput:
    def __init__(self, excerpt: _CommandLog, audit: BuildAuditLog | None):
        self.excerpt = excerpt
        self.audit = audit

    def push(self, chunk: bytes) -> None:
        self.excerpt.push(chunk)
        if self.audit is not None:
            self.audit.push(chunk)


async def _docker(arguments: list[str], log: _ChunkSink) -> int:
    return await _docker_output(arguments, log.push)


async def _docker_output(arguments: list[str], push: Callable[[bytes], None]) -> int:
    process = await asyncio.create_subprocess_exec(
        "docker", *arguments, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT,
        stdin=asyncio.subprocess.DEVNULL,
    )
    assert process.stdout is not None
    try:
        while chunk := await process.stdout.read(8192):
            push(chunk)
        return await process.wait()
    finally:
        if process.returncode is None:
            with CancelScope(shield=True):
                try:
                    process.kill()
                except ProcessLookupError:
                    pass
                await process.wait()


async def _task_containers(task_id: UUID) -> list[str] | None:
    output = bytearray()
    code = await _docker_output(
        ["ps", "--all", "--quiet", "--no-trunc", "--filter", f"label={TASK_LABEL}={task_id}"],
        output.extend,
    )
    ids = output.split()
    if code != 0 or any(not re.fullmatch(rb"[0-9a-f]{64}", id_) for id_ in ids):
        return None
    return [id_.decode("ascii") for id_ in ids]


async def stop_task_containers(task_id: UUID) -> bool:
    try:
        async with asyncio.timeout(2.5):
            ids = await _task_containers(task_id)
            if not ids:
                return ids == []
            await _docker(["rm", "--force", *ids], _CommandLog())
            # 另一个请求也可能先删掉容器，以重查结果为准。
            return await _task_containers(task_id) == []
    except (OSError, TimeoutError):
        return False


async def _create_container(arguments: list[str], log: _ChunkSink, deadline: float) -> int:
    async def create() -> int:
        async with asyncio.timeout_at(deadline):
            return await _docker(arguments, log)

    creating = asyncio.create_task(create())
    try:
        return await asyncio.shield(creating)
    except asyncio.CancelledError:
        # 等 daemon 完成创建，再按名称清理，避免先 rm 后创建。
        with CancelScope(shield=True):
            await asyncio.gather(creating, return_exceptions=True)
        raise


def _staging_relative(workspace: Path) -> Path:
    staging = Path(os.environ["PAIMENG_WORKSPACE_ROOT"]).resolve(strict=True) / "code_staging"
    relative = workspace.resolve(strict=True).relative_to(staging)
    if not relative.parts:
        raise ValueError("构建容器只能挂载本轮临时目录")
    return relative


def _prepare_workspace_owner(workspace: Path) -> None:
    if os.name != "posix" or os.geteuid() != 0 or not os.environ.get("PAIMENG_DOCKER_STAGING_HOST"):
        return
    # Windows 本地 Java 以 umask 077 创建任务目录，Agent 写入的文件也可能归 root 所有。
    # 只把已通过 scan_workspace 的本轮目录交给 Node 用户，保留所属组和普通读写执行权限。
    _staging_relative(workspace)
    if workspace.absolute() != workspace.resolve(strict=True):
        raise WorkspaceError("本轮临时目录经过链接")

    def fail_walk(error: OSError) -> None:
        raise error

    try:
        for _, _, files, fd in os.fwalk(workspace, onerror=fail_walk, follow_symlinks=False):
            if os.fstat(fd).st_uid != NODE_UID:
                os.fchown(fd, NODE_UID, -1)
            for name in files:
                info = os.stat(name, dir_fd=fd, follow_symlinks=False)
                if stat.S_ISREG(info.st_mode) and info.st_uid != NODE_UID:
                    os.chown(name, NODE_UID, -1, dir_fd=fd, follow_symlinks=False)
    except OSError as error:
        raise WorkspaceError("无法把本轮临时目录交给构建用户") from error


def _mount(workspace: Path) -> str:
    source = str(workspace)
    host_staging = os.environ.get("PAIMENG_DOCKER_STAGING_HOST")
    if host_staging:
        # Docker Desktop 按 Windows 宿主机路径挂载本轮目录。
        relative = _staging_relative(workspace)
        source = PureWindowsPath(host_staging).joinpath(*relative.parts).as_posix()
    result = io.StringIO()
    csv.writer(result, lineterminator="").writerow(
        ["type=bind", f"source={source}", "target=/workspace"]
    )
    return result.getvalue()


async def _run_container(
    workspace: Path, step: str, command: list[str], timeout: int, *, network: bool = False,
    sensitive_urls: SensitiveURLs | None = None, task_id: UUID | None = None,
    audit_log: BuildAuditLog | None = None, source_digest: str | None = None,
    masks: list[str] | None = None,
) -> BuildResult:
    name = f"paimeng-npm-{uuid4().hex}"
    user = f"{NODE_UID}:{NODE_GID}"
    if os.name == "posix" and os.geteuid() != 0:
        user = f"{os.geteuid()}:{os.getegid()}"
    # Docker CLI 可以把本机配置的代理 URL 自动注入容器，其中可能带认证信息。
    empty_proxies = [f"--env={name}=" for key in PROXY_VARIABLES for name in (key, key.lower())]
    if source_digest is None:
        mounts = ["--mount", _mount(workspace)]
    else:
        mode = "windows" if os.name == "nt" else "posix"
        command = ["node", "--input-type=module", "-e", SOURCE_GUARD, source_digest, mode, *command]
        mounts = [
            *bind(workspace, workspace, "/workspace"),
            *bind(workspace, workspace / "node_modules", "/workspace/node_modules", writable=True),
            *bind(workspace, workspace / "dist", "/workspace/dist", writable=step == "build"),
            *(masks or []),
        ]
    create = [
        "create", "--name", name, "--pull", "missing", "--init", "--log-driver=none", "--entrypoint", command[0],
        "--user", user, "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges=true",
        "--pids-limit", "128", "--memory", "768m", "--memory-swap", "768m", "--cpus", "2",
        "--network", "bridge" if network else "none",
        *mounts, "--workdir", "/workspace",
        "--tmpfs", "/tmp:rw,nosuid,nodev,size=512m,mode=1777",
        "--env", "HOME=/tmp", "--env", "NPM_CONFIG_CACHE=/tmp/npm-cache", "--env", "CI=true",
        *empty_proxies,
        *([f"--label={TASK_LABEL}={task_id}"] if task_id is not None else []),
        NODE_IMAGE, *command[1:],
    ]
    log = _CommandLog(sensitive_urls)
    try:
        deadline = asyncio.get_running_loop().time() + timeout
        if await _create_container(create, _BuildCommandOutput(log, audit_log), deadline) != 0:
            if audit_log is not None:
                audit_log.failure("container", "无法创建构建容器")
            return BuildResult(False, "container", log.excerpt() or "无法创建构建容器")
        if audit_log is not None:
            audit_log.command_boundary()
        log = _CommandLog(sensitive_urls)
        async with asyncio.timeout_at(deadline):
            code = await _docker(["start", "--attach", name], _BuildCommandOutput(log, audit_log))
            if audit_log is not None:
                if code:
                    audit_log.failure(step, f"退出码 {code}")
                else:
                    audit_log.command_boundary()
            return BuildResult(code == 0, step, "" if code == 0 else log.excerpt() or f"退出码 {code}")
    except TimeoutError:
        detail = log.excerpt()
        timing = f"{step} 超过 {timeout} 秒，已停止本次构建"
        if audit_log is not None:
            audit_log.failure(step, timing, interrupted=True)
        return BuildResult(False, step, (timing + "\n" + detail)[:MAX_BUILD_LOG].rstrip())
    except OSError:
        if audit_log is not None:
            audit_log.failure("container", "无法启动 Docker CLI", interrupted=True)
        return BuildResult(False, "container", "无法启动 Docker CLI")
    finally:
        with CancelScope(shield=True):
            try:
                async with asyncio.timeout(20):
                    cleanup_log = _CommandLog(sensitive_urls)
                    removed = await _docker(["rm", "--force", name], cleanup_log)
                    if removed and "No such container" not in cleanup_log.excerpt():
                        logger.error("清理构建容器失败，name=%s", name)
            except (OSError, TimeoutError):
                logger.error("无法清理构建容器，name=%s", name)


class NpmBuilder:
    def __init__(self, *, sensitive_urls: SensitiveURLs | None = None, task_id: UUID | None = None):
        self.sensitive_urls = sensitive_urls or SensitiveURLs()
        self.task_id = task_id
        self._installed_signature: tuple[bytes, bytes | None] | None = None

    async def build(
        self, workspace: Path, audit_log: BuildAuditLog | None = None, *, source_digest: str | None = None,
    ) -> BuildResult:
        audit = audit_log if audit_log is not None else BuildAuditLog(self.sensitive_urls)
        try:
            if source_digest is None:
                result = await self._build(workspace, audit)
            else:
                result = await self._build_direct(workspace, audit, source_digest)
        except WorkspaceError as exc:
            audit.exception(exc, stage="workspace")
            raise
        except Exception as exc:
            audit.exception(exc)
            raise
        if not result.success and not audit.failure_recorded:
            audit.failure(result.step, result.log)
        return result

    async def _build(self, workspace: Path, audit: BuildAuditLog) -> BuildResult:
        package = resolve_safe_path(workspace, "package.json")
        if not package.is_file():
            return BuildResult(False, "install", "缺少 package.json，请补齐项目依赖和 build 脚本")

        scan_workspace(workspace)
        _prepare_workspace_owner(workspace)
        audit.stage = "install"
        signature = self._dependency_signature(workspace, package)
        if signature != self._installed_signature:
            # 仅依赖下载使用网络，项目生命周期和构建脚本都在断网容器内运行。
            deadline = monotonic() + INSTALL_TIMEOUT
            install = await _run_container(
                workspace, "install",
                ["npm", "install", "--ignore-scripts", "--no-audit", "--no-fund"],
                INSTALL_TIMEOUT, network=True, sensitive_urls=self.sensitive_urls, task_id=self.task_id,
                audit_log=audit,
            )
            if not install.success:
                return install
            scan_workspace(workspace)
            remaining = int(deadline - monotonic())
            if remaining <= 0:
                return BuildResult(False, "install", f"安装依赖超过 {INSTALL_TIMEOUT} 秒")
            rebuild = await _run_container(
                workspace, "install", ["npm", "rebuild", "--offline"], remaining,
                sensitive_urls=self.sensitive_urls, task_id=self.task_id,
                audit_log=audit,
            )
            if not rebuild.success:
                return rebuild
            scan_workspace(workspace)
            self._installed_signature = self._dependency_signature(workspace, package)

        # 续改复制过来的 dist 不能被当成本次构建产物。
        audit.stage = "build"
        dist = workspace / "dist"
        if dist.is_symlink() or dist.is_junction():
            raise WorkspaceError("构建产物目录不能是链接")
        if dist.is_dir():
            shutil.rmtree(dist)
        elif dist.exists():
            dist.unlink()
        result = await _run_container(
            workspace, "build", ["npm", "run", "build"], BUILD_TIMEOUT,
            sensitive_urls=self.sensitive_urls, task_id=self.task_id,
            audit_log=audit,
        )
        scan_workspace(workspace)
        if not result.success:
            return result
        index = resolve_safe_path(workspace, "dist/index.html")
        if not index.is_file() or index.stat().st_size == 0:
            return BuildResult(False, "build", "构建没有生成非空的 dist/index.html")
        return result

    async def _build_direct(self, workspace: Path, audit: BuildAuditLog, source_digest: str) -> BuildResult:
        if not resolve_safe_path(workspace, "package.json").is_file():
            return BuildResult(False, "install", "缺少 package.json，请先生成并暂存依赖清单")
        locked = resolve_safe_path(workspace, "package-lock.json").is_file()
        install = ["npm", "ci"] if locked else ["npm", "install", "--package-lock=false"]

        masks = prepare(workspace)
        deadline = monotonic() + INSTALL_TIMEOUT
        commands = [
            ("install", [*install, "--ignore-scripts", "--no-audit", "--no-fund"], True),
            ("install", ["npm", "rebuild", "--offline"], False),
            ("build", ["npm", "run", "build"], False),
        ]
        for step, command, network in commands:
            audit.stage = step
            timeout = BUILD_TIMEOUT if step == "build" else int(deadline - monotonic())
            if timeout <= 0:
                return BuildResult(False, step, f"安装依赖超过 {INSTALL_TIMEOUT} 秒")
            result = await _run_container(
                workspace, step, command, timeout, network=network,
                sensitive_urls=self.sensitive_urls, task_id=self.task_id, audit_log=audit,
                source_digest=source_digest, masks=masks,
            )
            if not result.success:
                return result
        try:
            artifact_digest(workspace / "dist")
        except (FileNotFoundError, WorkspaceError) as exc:
            return BuildResult(False, "build", str(exc) if isinstance(exc, WorkspaceError) else "构建没有生成 dist")
        if self.task_id is not None and not await stop_task_containers(self.task_id):
            return BuildResult(False, "container", "无法确认本次构建容器已退出")
        return result

    @staticmethod
    def _dependency_signature(workspace: Path, package: Path) -> tuple[bytes, bytes | None]:
        lockfile = resolve_safe_path(workspace, "package-lock.json")
        return (
            hashlib.sha256(package.read_bytes()).digest(),
            hashlib.sha256(lockfile.read_bytes()).digest() if lockfile.is_file() else None,
        )

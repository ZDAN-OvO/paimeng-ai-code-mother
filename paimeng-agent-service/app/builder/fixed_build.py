import asyncio
import hashlib
import json
import logging
import os
import shutil
import stat
from collections.abc import Awaitable, Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from tempfile import NamedTemporaryFile, mkdtemp
from time import monotonic
from typing import Annotated, Literal, Self
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, JsonValue, SecretStr, StringConstraints, model_validator

from app.builder.fixed_npm import FixedBuildError, build_vue
from app.builder.npm_builder import NODE_IMAGE, docker_daemon_id, stop_build_containers
from app.config import Settings
from app.db.models import MAX_BIGINT
from app.routing.type_router import CodeGenType
from app.tools.source_client import SourceClient, SourceExecution
from app.tools.source_tools import CommitId
from app.tools.static_validator import validate_public_assets, validate_static
from app.tools.workspace_tools import WorkspaceError

logger = logging.getLogger(__name__)
STATIC_VALIDATOR_VERSION = "1"
MAX_ARTIFACT_FILES = 10_000
MAX_ARTIFACT_BYTES = 64 * 1024 * 1024
MAX_ARTIFACT_FILE_BYTES = 16 * 1024 * 1024
MAX_LOCKFILE_BYTES = 4 * 1024 * 1024
Digest = Annotated[str, StringConstraints(pattern=r"^[0-9a-f]{64}$")]
BuildStatus = Literal["succeeded", "failed", "cancelled"]
CancelStatus = Literal["stopped", "pending"]


class BuildRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    appId: Annotated[str, StringConstraints(strict=True, pattern=r"^[1-9][0-9]{0,18}$")]
    taskId: UUID
    workspaceGeneration: int = Field(strict=True, gt=0, le=MAX_BIGINT)
    buildId: UUID
    commitId: CommitId
    codeGenType: CodeGenType
    phase: Literal["prepare", "build"]
    directoryId: UUID
    executionToken: SecretStr
    inputHash: Digest
    lockfileSha256: Digest | None = None
    environment: dict[str, JsonValue] | None = None

    @model_validator(mode="after")
    def validate_request(self) -> Self:
        if int(self.appId) > MAX_BIGINT or not self.executionToken.get_secret_value().strip():
            raise ValueError("应用或任务授权无效")
        if self.phase == "prepare" and self.codeGenType != "vue_project":
            raise ValueError("只有 Vue 项目需要准备依赖锁文件")
        if self.directoryId != self.buildId:
            raise ValueError("构建目录标识必须与构建标识一致")
        return self

    def execution(self) -> SourceExecution:
        return SourceExecution(int(self.appId), self.taskId, self.workspaceGeneration, self.executionToken)


def _valid_directory(path: Path) -> bool:
    return not path.is_symlink() and not path.is_junction() and path.is_dir()


def _job(root: Path | None, identifier: UUID) -> Path:
    if root is None or not root.is_absolute() or any(not _valid_directory(path) for path in (root, *root.parents)):
        raise FixedBuildError("BUILD_DIRECTORY_INVALID")
    directory = root / str(identifier)
    if not _valid_directory(directory):
        raise FixedBuildError("BUILD_DIRECTORY_INVALID")
    return directory


def _subdirectory(job: Path, name: str) -> Path:
    directory = job / name
    if not _valid_directory(directory):
        raise FixedBuildError("BUILD_DIRECTORY_INVALID")
    return directory


@contextmanager
def _execution_lock(work: Path) -> Iterator[bool]:
    path = work / "execution.lock"
    if path.is_symlink() or path.is_junction():
        raise FixedBuildError("BUILD_DIRECTORY_INVALID")
    fd = os.open(path, os.O_RDWR | os.O_CREAT | getattr(os, "O_NOFOLLOW", 0), 0o660)
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise FixedBuildError("BUILD_DIRECTORY_INVALID")
        if os.name == "nt":
            import msvcrt

            try:
                msvcrt.locking(fd, msvcrt.LK_NBLCK, 1)
            except OSError:
                yield False
                return
        else:
            import fcntl

            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                yield False
                return
        yield True
    finally:
        os.close(fd)


def _state(work: Path) -> dict:
    path = work / "execution.json"
    try:
        info = path.lstat()
    except FileNotFoundError:
        return {}
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        raise FixedBuildError("BUILD_DIRECTORY_INVALID")
    data = json.loads(path.read_bytes())
    if not isinstance(data, dict):
        raise FixedBuildError("BUILD_DIRECTORY_INVALID")
    return data


def _store(work: Path, data: dict) -> None:
    with NamedTemporaryFile(dir=work, prefix=".execution-", delete=False) as journal:
        path = Path(journal.name)
        journal.write(json.dumps(data, sort_keys=True).encode())
        journal.flush()
        os.fsync(journal.fileno())
    try:
        if os.name == "posix":
            os.chown(path, -1, work.stat().st_gid)
            path.chmod(0o660)
        path.replace(work / "execution.json")
        _sync_directory(work)
    finally:
        path.unlink(missing_ok=True)


def _sync_directory(directory: Path) -> None:
    if os.name == "posix":
        descriptor = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(descriptor)
        finally:
            os.close(descriptor)


def _request_key(request: BuildRequest) -> str:
    fields = request.model_dump(mode="json", exclude={"executionToken"})
    fields["executionToken"] = request.executionToken.get_secret_value()
    return hashlib.sha256(json.dumps(fields, sort_keys=True).encode()).hexdigest()


def _plain_tree(root: Path) -> None:
    pending = [root]
    while pending:
        path = pending.pop()
        if path.is_symlink() or path.is_junction():
            raise FixedBuildError("BUILD_UNSAFE_FILE")
        info = path.lstat()
        if stat.S_ISDIR(info.st_mode):
            pending.extend(path.iterdir())
        elif not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise FixedBuildError("BUILD_UNSAFE_FILE")


def _copy_input(source: Path, workspace: Path) -> None:
    _plain_tree(source)
    shutil.copytree(source, workspace)
    if os.name == "posix":
        for entry in (workspace, *workspace.rglob("*")):
            if os.geteuid() == 0:
                # 旧构建容器以非 root 身份运行，Docker 只挂载此临时副本。
                os.chown(entry, 1000, 1000)
            entry.chmod(entry.stat().st_mode | (0o700 if entry.is_dir() else 0o600))


async def _filesystem[T](function, *args) -> T:
    work = asyncio.create_task(asyncio.to_thread(function, *args))
    try:
        return await asyncio.shield(work)
    except asyncio.CancelledError:
        # 等待文件操作退出，再通知 Java 可以回收本次构建目录。
        await asyncio.gather(work, return_exceptions=True)
        raise


def _collect(request: BuildRequest, result: Path, release: Path, private_bucket: str | None) -> None:
    if request.phase == "prepare":
        release.mkdir()
        if result.is_symlink() or result.is_junction() or not result.is_file():
            raise FixedBuildError("NPM_LOCKFILE_INVALID")
        if result.stat().st_size > MAX_LOCKFILE_BYTES:
            raise FixedBuildError("NPM_LOCKFILE_INVALID")
        shutil.copyfile(result, release / "package-lock.json")
        return
    collect_build_artifact(result, release, request.codeGenType, private_bucket)


def collect_build_artifact(result: Path, release: Path, codegen: CodeGenType, private_bucket: str | None) -> None:
    if not result.is_dir():
        raise FixedBuildError("BUILD_OUTPUT_INVALID")
    _plain_tree(result)
    release.mkdir()
    files = 0
    total_bytes = 0
    folders = [(result, release, 0)]
    while folders:
        source_dir, release_dir, depth = folders.pop()
        for path in source_dir.iterdir():
            if path.name == ".gitignore" and codegen != "vue_project":
                continue
            if path.name.startswith(".") or "\\" in path.name or any(ord(char) < 32 or 127 <= ord(char) <= 159 for char in path.name):
                raise FixedBuildError("BUILD_OUTPUT_INVALID")
            target = release_dir / path.name
            if path.is_dir():
                if depth >= 31:
                    raise FixedBuildError("BUILD_OUTPUT_INVALID")
                target.mkdir()
                folders.append((path, target, depth + 1))
                continue
            size = path.stat().st_size
            files += 1
            total_bytes += size
            if files > MAX_ARTIFACT_FILES or size > MAX_ARTIFACT_FILE_BYTES or total_bytes > MAX_ARTIFACT_BYTES:
                raise FixedBuildError("BUILD_OUTPUT_TOO_LARGE")
            shutil.copyfile(path, target)
    mode = "html" if codegen == "vue_project" else codegen
    validate_static(release, mode, private_bucket)


async def _execute(
    request: BuildRequest, settings: Settings, job: Path, work: Path, environment: dict,
    mark_container_use: Callable[[], Awaitable[None]],
) -> None:
    if request.environment and request.environment != environment:
        raise FixedBuildError("BUILD_ENVIRONMENT_UNAVAILABLE")
    source = _subdirectory(job, "input")
    output = _subdirectory(job, "output")
    if any(output.iterdir()):
        raise FixedBuildError("BUILD_OUTPUT_PREEXISTING")
    temp = Path(mkdtemp(dir=work, prefix=".python-build-"))
    working = temp / "workspace"
    release = temp / "release"
    if request.codeGenType == "vue_project":
        await _filesystem(_copy_input, source, working)
        await _filesystem(validate_public_assets, working, settings.cos_private_client_bucket)
        result = await build_vue(
            working, request.buildId, request.phase, request.lockfileSha256, settings, mark_container_use,
        )
    else:
        result = source
    await _filesystem(_collect, request, result, release, settings.cos_private_client_bucket)
    await _filesystem(_publish, release, output)


def _publish(release: Path, output: Path) -> None:
    if os.name == "posix":
        gid = output.stat().st_gid
        for path in release.rglob("*"):
            os.chown(path, -1, gid)
            if path.is_dir():
                path.chmod(0o750)
            else:
                path.chmod(0o640)
                with path.open("rb") as file:
                    os.fsync(file.fileno())
        for directory, _, _ in release.walk(top_down=False):
            _sync_directory(directory)
    for path in release.iterdir():
        path.rename(output / path.name)
    _sync_directory(output)


def _remove_entry(path: Path) -> None:
    if _valid_directory(path):
        shutil.rmtree(path)
    else:
        path.unlink(missing_ok=True)


def _clean_attempt(work: Path, output: Path | None = None) -> None:
    for path in work.glob(".python-build-*"):
        _remove_entry(path)
    if output is not None:
        for path in output.iterdir():
            _remove_entry(path)
        _sync_directory(output)


@dataclass
class _Build:
    request: BuildRequest
    driver: asyncio.Task | None = None
    worker: asyncio.Task | None = None
    cancelled: bool = False
    result: dict | None = None
    reported: bool = False
    expires: float = float("inf")

    def stop(self) -> None:
        if self.cancelled:
            return
        self.cancelled = True
        if self.worker is not None:
            self.worker.cancel()

class FixedBuilds:
    def __init__(self, settings: Settings, source: SourceClient):
        self.settings = settings
        self.source = source
        self.entries: dict[UUID, _Build] = {}
        self.stops: dict[UUID, float] = {}
        self.stop_checks: dict[UUID, asyncio.Task] = {}

    def _prune(self) -> None:
        now = monotonic()
        self.entries = {key: value for key, value in self.entries.items() if value.expires > now}
        self.stops = {key: value for key, value in self.stops.items() if value > now}

    def launch(self, request: BuildRequest) -> bool:
        self._prune()
        previous = self.entries.get(request.buildId)
        if previous is not None:
            if previous.request != request:
                return False
            if not previous.reported and (previous.driver is None or previous.driver.done()):
                self._start(previous)
            return True
        if request.buildId in self.stops:
            return False
        try:
            work = _subdirectory(_job(self.settings.source_build_root, request.buildId), "work")
            existing = _state(work)
        except (FixedBuildError, OSError, ValueError):
            return False
        key = _request_key(request)
        if existing.get("stopRequested") or existing.get("cancelled") or existing.get("key", key) != key:
            return False
        entry = _Build(request)
        self.entries[request.buildId] = entry
        self._start(entry)
        return True

    def _start(self, entry: _Build) -> None:
        entry.expires = float("inf")
        entry.driver = asyncio.create_task(self._drive(entry))

    async def _drive(self, entry: _Build) -> None:
        request = entry.request
        try:
            job = _job(self.settings.source_build_root, request.buildId)
            work = _subdirectory(job, "work")
            with _execution_lock(work) as locked:
                if locked:
                    await self._locked_drive(entry, job, work)
        except (FixedBuildError, OSError, ValueError) as exc:
            logger.warning("构建目录执行状态未确认，buildId=%s，type=%s", request.buildId, type(exc).__name__)
        finally:
            entry.expires = monotonic() + 3600

    async def _locked_drive(self, entry: _Build, job: Path, work: Path) -> None:
        request = entry.request
        state = _state(work)
        key = _request_key(request)
        if state.get("key", key) != key or state.get("stopRequested") or state.get("cancelled"):
            return
        if state.get("reported"):
            entry.reported = True
            return
        owner = state.get("daemon")
        if owner is not None:
            if await docker_daemon_id() != owner or not await stop_build_containers(request.buildId):
                logger.warning("构建 Docker 执行节点未确认，buildId=%s", request.buildId)
                return
        output = _subdirectory(job, "output")
        entry.result = state.get("result")
        if entry.result is None:
            await _filesystem(_clean_attempt, work, output if "key" in state else None)
            state["key"] = key
            _store(work, state)
            entry.result = await self._run(entry, job, work, state)
            if daemon := state.get("daemon"):
                if await docker_daemon_id() != daemon or not await stop_build_containers(request.buildId):
                    logger.warning("构建容器退出未确认，buildId=%s", request.buildId)
                    return
            if entry.cancelled:
                entry.result = {**entry.result, "status": "cancelled"}
                entry.result.pop("errorCode", None)
            output_to_clean = output if entry.result["status"] != "succeeded" else None
            await _filesystem(_clean_attempt, work, output_to_clean)
            state["result"] = entry.result
            _store(work, state)
        # 在第一次回调前持久化终态。回调重试必须发送相同内容。
        entry.reported = await self.source.report_build(request.execution(), entry.result)
        if entry.reported:
            state["reported"] = True
            if work.is_dir():
                _store(work, state)

    async def _run(self, entry: _Build, job: Path, work: Path, state: dict) -> dict:
        request = entry.request
        vue = request.codeGenType == "vue_project"
        environment = {"nodeImage": NODE_IMAGE} if vue else {"staticValidatorVersion": STATIC_VALIDATOR_VERSION}

        async def claim_daemon() -> None:
            daemon = await docker_daemon_id()
            if daemon is None or state.get("daemon", daemon) != daemon:
                raise FixedBuildError("BUILD_ENVIRONMENT_UNAVAILABLE")
            state["daemon"] = daemon
            _store(work, state)

        status: BuildStatus = "cancelled"
        code = None
        if not entry.cancelled:
            entry.worker = asyncio.create_task(_execute(request, self.settings, job, work, environment, claim_daemon))
            try:
                await entry.worker
            except asyncio.CancelledError:
                if not entry.cancelled:
                    raise
            except FixedBuildError as exc:
                status, code = "failed", exc.code
            except (WorkspaceError, OSError, ValueError):
                status, code = "failed", "BUILD_OUTPUT_INVALID"
            except Exception as exc:
                status, code = "failed", "BUILD_FAILED"
                logger.error("构建执行异常，buildId=%s，type=%s", request.buildId, type(exc).__name__)
            else:
                status = "succeeded"
            finally:
                entry.worker = None
        result = {
            "buildId": str(request.buildId), "commitId": request.commitId, "inputHash": request.inputHash,
            "status": status, "environment": environment,
        }
        if code is not None:
            result["errorCode"] = code
        return result

    async def cancel(self, build_id: UUID) -> CancelStatus:
        self._prune()
        self.stops[build_id] = monotonic() + 3600
        if entry := self.entries.get(build_id):
            entry.stop()
            if entry.driver is not None and not entry.driver.done():
                return "pending"
        try:
            root = self.settings.source_build_root
            if root is None or not _valid_directory(root):
                return "pending"
            job = root / str(build_id)
            if not job.exists() and not job.is_symlink() and not job.is_junction():
                return "pending"
            work = _subdirectory(_job(root, build_id), "work")
            with _execution_lock(work) as locked:
                if not locked:
                    return "pending"
                state = _state(work)
                if state.get("cancelled"):
                    return "stopped"
                if state.get("daemon") and "result" not in state:
                    if not state.get("stopRequested"):
                        state["stopRequested"] = True
                        _store(work, state)
                    if build_id not in self.stop_checks:
                        self.stop_checks[build_id] = asyncio.create_task(self._confirm_orphan_stop(build_id, work))
                    return "pending"
                state["cancelled"] = True
                _store(work, state)
                return "stopped"
        except (FixedBuildError, OSError, ValueError, TimeoutError):
            return "pending"

    async def _confirm_orphan_stop(self, build_id: UUID, work: Path) -> None:
        try:
            with _execution_lock(work) as locked:
                if not locked:
                    return
                state = _state(work)
                if await docker_daemon_id() == state.get("daemon") and await stop_build_containers(build_id):
                    state["cancelled"] = True
                    _store(work, state)
        except (FixedBuildError, OSError, ValueError):
            logger.warning("构建停止状态未确认，buildId=%s", build_id)
        finally:
            self.stop_checks.pop(build_id, None)

    async def close(self) -> None:
        active = [entry for entry in self.entries.values() if entry.driver is not None and not entry.driver.done()]
        for entry in active:
            entry.stop()
        await asyncio.gather(*(entry.driver for entry in active), *self.stop_checks.values())

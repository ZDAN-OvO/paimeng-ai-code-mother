import asyncio
import hashlib
import os
import re
import shutil
import stat
from collections.abc import Iterable
from dataclasses import dataclass
from pathlib import Path
from uuid import UUID, uuid4

from anyio import CancelScope

from app.tools.workspace_paths import PRIVATE_NAMES, WorkspaceError, checked_info, source_path, workspace_entries

MAIN = "refs/heads/main"
STASH = "refs/paimeng/stashes/"
OID = re.compile(r"[0-9a-f]{40}")
ZERO = "0" * 40
CONFIG = b"[core]\n\trepositoryformatversion = 0\n\tbare = false\n\tautocrlf = false\n"
# Windows 上的工作区不保存 POSIX 可执行位。
CONFIG += b"\tfilemode = false\n" if os.name == "nt" else b"\tfilemode = true\n"


@dataclass(frozen=True)
class Entry:
    mode: str
    oid: str


Tree = dict[str, Entry]


def changed(left: Tree, right: Tree) -> list[str]:
    return sorted(path for path in left.keys() | right.keys() if left.get(path) != right.get(path))


def select(tree: Tree, paths: Iterable[str]) -> Tree:
    return {path: tree[path] for path in paths if path in tree}


def replace_entries(before: Tree, after: Tree, paths: Iterable[str]) -> Tree:
    selected = set(paths)
    result = {path: entry for path, entry in before.items() if path not in selected}
    result.update(select(after, selected))
    aliases = {}
    for path in result:
        parts = path.split("/")
        for length in range(1, len(parts) + 1):
            prefix = "/".join(parts[:length])
            if aliases.setdefault(prefix.casefold(), prefix) != prefix:
                raise WorkspaceError("所选路径会产生大小写冲突，当前内容已保留")
            if length < len(parts) and prefix in result:
                raise WorkspaceError("所选路径与现有文件或目录冲突，当前内容已保留")
    return result


def checked_oid(value: str) -> str:
    if OID.fullmatch(value) is None:
        raise WorkspaceError("Git 对象标识无效")
    return value


class LocalGit:
    def __init__(self, workspace: Path, *, vue: bool):
        self.workspace = workspace
        self.metadata = workspace / ".git"
        self.vue = vue

    def present(self) -> bool:
        return os.path.lexists(self.metadata)

    def check(self) -> None:
        if not self.present() or not stat.S_ISDIR(checked_info(self.metadata).st_mode):
            raise WorkspaceError("应用本地仓库尚未初始化或目录无效")
        # 所有子进程在服务创建的仓库格式上运行。拒绝外部对象库、配置、活动钩子和链接。
        config = self.metadata / "config"
        if checked_info(config, regular_only=True).st_size != len(CONFIG) or config.read_bytes() != CONFIG:
            raise WorkspaceError("本地仓库配置与服务创建的格式不符")
        head = self.metadata / "HEAD"
        if checked_info(head, regular_only=True).st_size > 24 or head.read_bytes().strip() != b"ref: refs/heads/main":
            raise WorkspaceError("本地仓库必须位于 main 分支")
        for path, directories, files in self.metadata.walk(follow_symlinks=False):
            for name in directories + files:
                checked_info(path / name)
        if any((self.metadata / name).exists() for name in (
            "objects/info/alternates", "objects/info/http-alternates", "config.worktree",
            "commondir", "info/grafts", "shallow", "refs/replace", "hooks", "worktrees",
        )):
            raise WorkspaceError("本地仓库包含不支持的 Git 配置或扩展")

    def path(self, path: str) -> str:
        if not source_path(path, vue=self.vue):
            raise WorkspaceError("版本操作仅限应用源码路径")
        return path

    async def git(
        self, *arguments: str, data: bytes = b"", index: Path | None = None, allowed: tuple[int, ...] = (0,),
    ) -> bytes:
        program = shutil.which("git")
        if program is None:
            raise WorkspaceError("服务未安装 Git")
        env = {key: os.environ[key] for key in ("PATH", "SystemRoot", "SYSTEMROOT", "WINDIR", "TEMP", "TMP")
               if key in os.environ}
        env.update({
            "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_SYSTEM": os.devnull, "GIT_CONFIG_GLOBAL": os.devnull,
            "GIT_ATTR_NOSYSTEM": "1", "GIT_NO_REPLACE_OBJECTS": "1", "GIT_OPTIONAL_LOCKS": "0",
            "GIT_TERMINAL_PROMPT": "0", "GIT_PROTOCOL_FROM_USER": "0", "GIT_ALLOW_PROTOCOL": "",
            "GIT_AUTHOR_NAME": "Paimeng Agent", "GIT_AUTHOR_EMAIL": "agent@paimeng.local",
            "GIT_COMMITTER_NAME": "Paimeng Agent", "GIT_COMMITTER_EMAIL": "agent@paimeng.local",
        })
        if index is not None:
            env["GIT_INDEX_FILE"] = str(index)

        async def spawn():
            return await asyncio.create_subprocess_exec(
                program, "-c", f"safe.directory={self.workspace.as_posix()}", "-c", f"core.hooksPath={os.devnull}",
                "-c", "core.fsmonitor=false", "-c", "gc.auto=0", "-c", "maintenance.auto=false",
                f"--git-dir={self.metadata}", f"--work-tree={self.workspace}", *arguments,
                cwd=self.workspace, env=env,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
            )

        process = None
        communicating = None
        starting = asyncio.create_task(spawn())
        try:
            process = await asyncio.shield(starting)
            communicating = asyncio.create_task(process.communicate(data))
            async with asyncio.timeout(30):
                output, _ = await asyncio.shield(communicating)
        except TimeoutError:
            raise WorkspaceError("Git 操作超时") from None
        finally:
            with CancelScope(shield=True):
                if process is None:
                    await asyncio.gather(starting, return_exceptions=True)
                    if not starting.cancelled() and starting.exception() is None:
                        process = starting.result()
                if process is not None and process.returncode is None:
                    try:
                        process.kill()
                    except ProcessLookupError:
                        pass
                if communicating is not None:
                    await asyncio.gather(communicating, return_exceptions=True)
                elif process is not None:
                    await process.communicate()
        if process.returncode not in allowed:
            raise WorkspaceError("Git 操作失败，应用版本未获确认")
        return output

    async def init(self) -> None:
        if self.present():
            self.check()
            return
        async def initialize() -> None:
            # 模板为空，初始化不复制钩子。所有只读命令共享此固定配置。
            await self.git("init", "--template=", "--object-format=sha1", "--initial-branch=main", "--quiet")
            (self.metadata / "config").write_bytes(CONFIG)
            (self.metadata / "info").mkdir(exist_ok=True)
            exclusions = sorted(PRIVATE_NAMES | {".env", ".env.*"})
            if self.vue:
                exclusions.extend(["/node_modules/", "/dist/"])
            (self.metadata / "info" / "exclude").write_bytes(("\n".join(exclusions) + "\n").encode())
            self.check()

        initializing = asyncio.create_task(initialize())
        try:
            await asyncio.shield(initializing)
        except asyncio.CancelledError:
            # 等仓库初始化到可识别状态，再确认任务退出。取消不会留下半份 Git 配置。
            with CancelScope(shield=True):
                await asyncio.gather(initializing, return_exceptions=True)
            raise

    async def head(self) -> str | None:
        result = await self.git("rev-parse", "--verify", "--quiet", "HEAD", allowed=(0, 1))
        return checked_oid(result.decode().strip()) if result else None

    def _parse_tree(self, raw: bytes, *, index: bool) -> Tree:
        result = {}
        aliases = {}
        for record in raw.split(b"\0"):
            if not record:
                continue
            metadata, name = record.split(b"\t", 1)
            mode, second, third = metadata.decode("ascii").split()
            oid, kind = (second, third) if index else (third, second)
            path = self.path(name.decode("utf-8"))
            if mode not in {"100644", "100755"} or kind != ("0" if index else "blob") or path in result:
                raise WorkspaceError("索引或版本树含链接、子模块或未解决的冲突")
            parts = path.split("/")
            for length in range(1, len(parts) + 1):
                prefix = "/".join(parts[:length])
                if aliases.setdefault(prefix.casefold(), prefix) != prefix:
                    raise WorkspaceError("索引或版本树含大小写冲突的路径")
            result[path] = Entry(mode, checked_oid(oid))
        return result

    async def index(self) -> Tree:
        return self._parse_tree(await self.git("ls-files", "--stage", "-z"), index=True)

    async def tree(self, revision: str | None) -> Tree:
        if revision is None:
            return {}
        return self._parse_tree(await self.git("ls-tree", "-r", "-z", checked_oid(revision)), index=False)

    def work(self) -> Tree:
        result = {}
        for relative, path, mode in workspace_entries(self.workspace, source=True, vue=self.vue):
            with path.open("rb") as file:
                blob = hashlib.sha1(usedforsecurity=False)
                blob.update(f"blob {os.fstat(file.fileno()).st_size}\0".encode())
                while chunk := file.read(65536):
                    blob.update(chunk)
            result[relative] = Entry("100755" if mode & stat.S_IXUSR and os.name != "nt" else "100644", blob.hexdigest())
        return result

    async def write_blobs(self, files: Tree) -> None:
        if not files:
            return
        data = ("\n".join(files) + "\n").encode()
        actual = (await self.git("hash-object", "--no-filters", "-w", "--stdin-paths", data=data)).decode().splitlines()
        if actual != [entry.oid for entry in files.values()]:
            raise WorkspaceError("暂存期间源码发生变化，请重新读取工作区")

    async def update_index(self, paths: Iterable[str], entries: Tree, *, index: Path | None = None) -> None:
        paths = tuple(paths)
        if index is None:
            replace_entries(await self.index(), entries, paths)
        data = b"".join(f"0 {ZERO}\t{path}\0".encode() for path in paths)
        data += b"".join(f"{entry.mode} {entry.oid}\t{path}\0".encode() for path, entry in entries.items())
        if data:
            await self.git("update-index", "-z", "--index-info", data=data, index=index)

    async def index_tree(self) -> tuple[str, Tree]:
        tree = await self.index()
        oid = checked_oid((await self.git("write-tree")).strip().decode())
        if tree != await self.tree(oid):
            raise WorkspaceError("生成候选树时索引发生变化")
        return oid, tree

    async def snapshot_tree(self, entries: Tree, temporary: Path) -> str:
        try:
            await self.update_index((), entries, index=temporary)
            return checked_oid((await self.git("write-tree", index=temporary)).strip().decode())
        finally:
            temporary.unlink(missing_ok=True)

    async def commit_tree(self, tree: str, parents: Iterable[str], message: str) -> str:
        args = [arg for parent in parents for arg in ("-p", checked_oid(parent))]
        return checked_oid((await self.git(
            "commit-tree", checked_oid(tree), *args, "-F", "-", data=(message + "\n").encode(),
        )).strip().decode())

    async def advance(self, tree: str, before: str | None, message: str) -> str:
        commit = await self.commit_tree(tree, [before] if before else [], message)
        await self.git("update-ref", MAIN, commit, before or ZERO)
        return commit

    async def stashes(self) -> dict[str, str]:
        rows = await self.git("for-each-ref", "--format=%(refname) %(objectname)", STASH)
        result = {}
        for line in rows.decode().splitlines():
            ref, oid = line.split()
            identifier = ref.removeprefix(STASH)
            if ref != STASH + str(UUID(identifier)):
                raise WorkspaceError("收存标识无效")
            result[identifier] = checked_oid(oid)
        return result

    async def create_stash(self, identifier: UUID, base: Tree, index: Tree, work: Tree) -> None:
        temporary = self.metadata / f"paimeng-index-{identifier}"
        base_commit = await self.commit_tree(await self.snapshot_tree(base, temporary), [], "收存基线")
        index_commit = await self.commit_tree(await self.snapshot_tree(index, temporary), [], "收存索引")
        stash_commit = await self.commit_tree(
            await self.snapshot_tree(work, temporary), [base_commit, index_commit], "收存工作区",
        )
        await self.git("update-ref", STASH + str(identifier), stash_commit, ZERO)

    async def stash_trees(self, oid: str) -> tuple[Tree, Tree, Tree]:
        parents = (await self.git("rev-list", "--parents", "-n", "1", checked_oid(oid))).decode().split()
        if len(parents) != 3:
            raise WorkspaceError("收存记录不完整")
        return await self.tree(parents[1]), await self.tree(parents[2]), await self.tree(oid)

    async def replace_work(self, before: Tree, after: Tree, paths: list[str]) -> None:
        replacements = {}
        for relative in paths:
            if relative in after and before.get(relative) != after[relative]:
                entry = after[relative]
                replacements[relative] = (entry, await self.git("cat-file", "blob", entry.oid))
        current = self.work()
        if any(current.get(path) != before.get(path) for path in paths):
            raise WorkspaceError("工作区已变化，请先检查当前改动")
        replace_entries(current, after, paths)
        for relative in paths:
            target = self.workspace / relative
            if relative in replacements and target.is_dir() and relative not in before:
                removable = {self.workspace / name for name in paths if name in before and name not in after}
                if any(file not in removable for _, file, _ in workspace_entries(target)):
                    raise WorkspaceError("恢复路径与未选择的目录内容冲突，已保留原现场")
        for relative in paths:
            if relative in before and relative not in after:
                (self.workspace / relative).unlink()
        for relative, (entry, data) in replacements.items():
            target = self.workspace / relative
            if target.is_dir():
                for directory, _, _ in target.walk(top_down=False):
                    directory.rmdir()
            target.parent.mkdir(parents=True, exist_ok=True)
            temporary = self.metadata / f"paimeng-file-{uuid4()}"
            try:
                with temporary.open("xb") as file:
                    file.write(data)
                if os.name != "nt":
                    mode = target.stat().st_mode & 0o777 if target.exists() else temporary.stat().st_mode & 0o777
                    temporary.chmod(mode | stat.S_IXUSR if entry.mode == "100755" else mode & ~0o111)
                temporary.replace(target)
            finally:
                temporary.unlink(missing_ok=True)

    async def restore(self, before: Tree, after: Tree, index_before: Tree, index_after: Tree, paths: list[str]) -> None:
        replace_entries(index_before, index_after, paths)
        if await self.index() != index_before:
            raise WorkspaceError("操作前索引已变化，当前改动已保留")

        async def apply() -> None:
            await self.replace_work(before, after, paths)
            await self.update_index(paths, select(index_after, paths))

        applying = asyncio.create_task(apply())
        try:
            await asyncio.shield(applying)
        except asyncio.CancelledError:
            # 等已开始的索引和磁盘更新结束再释放。原始内容由调用方先完成收存。
            with CancelScope(shield=True):
                await asyncio.gather(applying, return_exceptions=True)
            raise

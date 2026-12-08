import difflib
import hashlib
import json
from collections.abc import Awaitable, Callable
from pathlib import Path
from uuid import UUID, uuid4

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from app.agent.workspace_callbacks import WorkspaceCallbacks
from app.tools.git_authorization import discard_allowed, drop_allowed, rollback_allowed
from app.tools.image_publisher import ImageExecution
from app.tools.local_git import LocalGit, Tree, changed, select
from app.tools.workspace_paths import WorkspaceError, artifact_digest
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.tool_output import ToolResult, prepare_tool_output


class _Arguments(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class _Paths(_Arguments):
    paths: list[str] = Field(min_length=1, max_length=200, description="明确列出相对文件路径")


class _Diff(_Paths):
    staged: bool = Field(default=False, description="比较暂存与 HEAD，默认为工作区与暂存")


class _Commit(_Arguments):
    message: str = Field(min_length=1, max_length=160)


class _Stash(_Arguments):
    stashId: str = Field(min_length=36, max_length=36)


class _Rollback(_Arguments):
    revision: str = Field(pattern=r"^[0-9a-f]{7,40}$")


COMMANDS = {
    "gitInit": (_Arguments, "初始化应用本地 Git 仓库"),
    "gitStatus": (_Arguments, "查看 HEAD、暂存、未暂存、未跟踪的文件及收存"),
    "gitDiff": (_Diff, "查看指定源码文件差异"),
    "gitLog": (_Arguments, "查看 main 最近的提交"),
    "gitStage": (_Paths, "选择性暂存文件的当前内容或删除"),
    "gitUnstage": (_Paths, "取消指定路径暂存，保留磁盘原状"),
    "gitInitialSnapshot": (_Commit, "旧应用的首次快照，仅允许保存任务开始时的源码，不授予发布资格"),
    "gitCommit": (_Commit, "验证索引候选后提交，候选与 HEAD 相同则验证现有版本"),
    "gitStash": (_Paths, "收存选定路径的暂存、未暂存和未跟踪内容"),
    "gitRestoreStash": (_Stash, "恢复指定收存的暂存和工作区状态，保留收存记录"),
    "gitDropStash": (_Stash, "删除收存记录，需用户本轮明确授权"),
    "gitRollback": (_Rollback, "先收存现场再把目标版本恢复到工作区和索引，随后需调用 gitCommit 验证"),
    "gitDiscard": (_Paths, "放弃明确指定的未提交内容，需用户本轮明确授权"),
}
GIT_READ_ONLY = {"gitStatus", "gitDiff", "gitLog"}
SCHEMAS = [
    {"type": "function", "name": name, "description": description, "parameters": args.model_json_schema()}
    for name, (args, description) in COMMANDS.items()
]
GIT_PROMPT = (
    "当前应用使用同一个目录和本地 Git。先检查真实版本、暂存和收存状态。只读问答可以直接回答。"
    "新旧应用未初始化时按需 gitInit。旧应用先在改动前用 gitInitialSnapshot 保存现状。"
    "每完成一个逻辑节点，用 gitStage 选择文件并用 gitCommit 验证提交。"
    "验证要求工作区与索引候选一致。用 gitStash 暂时收存所选半成品，提交后可恢复并保留记录。"
    "按文件暂存，无法拆分同文件的修改时先保住原内容。"
    "仅在 gitCommit 确认后声称已验证，修改过站点后结束前须有已验证版本。"
    "gitRollback 由工具先收存现场，随后用 gitCommit 验证，通过才生成新的回滚提交。"
    "早于本轮的回滚、放弃路径或删除收存需要用户在本轮直接指定对象。"
    "用户可用普通话直接说明动作，并给出唯一提交哈希、具体相对文件路径或收存 UUID。"
    "引述、否定、假设或多个冲突的目标需要请用户澄清。"
)


class GitWorkspaceTools:
    def __init__(
        self, workspace: Path, *, vue: bool, urls: SensitiveURLs, user_message: str,
        callbacks: WorkspaceCallbacks, execution: ImageExecution, validate: Callable[[str], Awaitable[None]],
    ):
        self.repo = LocalGit(workspace, vue=vue)
        self.urls = urls
        self.user_message = user_message.strip()
        self.callbacks = callbacks
        self.execution = execution
        self.validate = validate
        self.start_head: str | None = None
        self.start_source: Tree = {}
        self.initial_snapshot_allowed = False
        self.started_site_work = False
        self.verified_head: str | None = None
        self.verified_digest: str | None = None

    async def begin(self) -> dict:
        self.start_source = self.repo.work()
        self.initial_snapshot_allowed = not self.repo.present() and bool(self.start_source)
        return await self.status(work=self.start_source)

    async def status(self, *, work: Tree | None = None) -> dict:
        repo = self.repo
        if not repo.present():
            actual = self.repo.work() if work is None else work
            return {"initialized": False, "head": None, "untracked": sorted(actual), "stashes": []}
        repo.check()
        head = await repo.head()
        index = await repo.index()
        actual = repo.work() if work is None else work
        if work is not None:
            self.start_head = head
        return {
            "initialized": True, "head": head, "staged": changed(await repo.tree(head), index),
            "unstaged": [path for path in changed(index, actual) if path in index],
            "untracked": sorted(actual.keys() - index.keys()), "stashes": list(await repo.stashes()),
        }

    async def call(self, name: str, raw: str) -> ToolResult:
        try:
            args = COMMANDS[name][0].model_validate_json(raw)
            result = await self.execute(name, args)
            message = "本地版本操作完成"
            if name == "gitCommit":
                revision = result["commit"][:12]
                message = f"已验证并提交 {revision}" if result["created"] else f"已验证当前版本 {revision}"
            elif name == "gitInitialSnapshot":
                message = f"已保存初始快照 {result['commit'][:12]}，等待验证"
            elif name == "gitRollback":
                message = f"已恢复 {result['restoredTreeFrom'][:12]} 的内容，等待验证"
            return prepare_tool_output(
                name, ToolResult(json.dumps(result, ensure_ascii=False), message), self.urls,
            )
        except ValidationError:
            message = "Git 工具参数格式错误"
        except WorkspaceError as exc:
            message = str(exc)
        except (OSError, ValueError) as exc:
            message = f"本地 Git 操作失败（{type(exc).__name__}）"
        return prepare_tool_output(name, ToolResult(message, message, is_error=True), self.urls)

    async def execute(self, name: str, args: _Arguments) -> dict:
        repo = self.repo
        if name == "gitInit":
            await repo.init()
            return await self.status()
        if name == "gitStatus":
            return await self.status()
        repo.check()
        head = await repo.head()
        if name == "gitLog":
            if head is None:
                return {"commits": []}
            raw = await repo.git("log", "-20", "-z", "--format=%H%x00%s", head)
            fields = raw.decode("utf-8", errors="replace").rstrip("\0").split("\0")
            return {"commits": [{"oid": oid, "message": text} for oid, text in zip(fields[::2], fields[1::2])]}

        base = await repo.tree(head)
        index = await repo.index()
        if name == "gitUnstage":
            paths = self._paths(args)
            await repo.update_index(paths, select(base, paths))
            return {"unstaged": paths}

        work = repo.work()
        if name == "gitStage":
            paths = self._paths(args)
            if any(path not in base and path not in index and path not in work for path in paths):
                raise WorkspaceError("指定文件既不存在也未被版本跟踪，请明确选择文件")
            entries = select(work, paths)
            await repo.write_blobs(entries)
            await repo.update_index(paths, entries)
            return {"staged": paths}
        if name == "gitDiff":
            paths = self._paths(args)
            assert isinstance(args, _Diff)
            return await self._diff(paths, base if args.staged else index, index if args.staged else work, args.staged)
        if name == "gitInitialSnapshot":
            if head or not self.initial_snapshot_allowed or work != self.start_source:
                raise WorkspaceError("初始快照只能保存旧应用在本轮开始时的完整源码")
            await repo.write_blobs(work)
            await repo.update_index(index, work)
            tree, entries = await repo.index_tree()
            if entries != self.start_source or repo.work() != entries:
                raise WorkspaceError("生成初始快照时源码或索引发生变化")
            commit = await repo.advance(tree, None, self._message(args))
            return {"commit": commit, "verified": False}
        if name == "gitCommit":
            return await self._commit(head, base, self._message(args))
        if name == "gitStash":
            identifier = await self._stash(self._paths(args), base, index, work)
            return {"stashId": str(identifier)}
        if name == "gitRollback":
            assert isinstance(args, _Rollback)
            return await self._rollback(args.revision, head, base, index, work)
        if name == "gitDiscard":
            paths = self._paths(args)
            if not discard_allowed(self.user_message, set(paths)):
                raise WorkspaceError("请用户直接确认放弃未提交改动的具体文件路径，当前改动已保留")
            await self._invalidate()
            await repo.restore(work, base, index, base, paths)
            return {"discarded": paths}

        assert isinstance(args, _Stash)
        identifier = str(UUID(args.stashId))
        stashes = await repo.stashes()
        if identifier not in stashes:
            raise WorkspaceError("指定收存不存在")
        oid = stashes[identifier]
        if name == "gitDropStash":
            if not drop_allowed(self.user_message, identifier):
                raise WorkspaceError("请用户直接指定要删除的收存标识，当前收存已保留")
            await repo.git("update-ref", "-d", f"refs/paimeng/stashes/{identifier}", oid)
            return {"deletedStashId": identifier}
        stored_base, stored_index, stored_work = await repo.stash_trees(oid)
        paths = sorted(stored_base.keys() | stored_index.keys() | stored_work.keys())
        if select(work, paths) != stored_base or select(index, paths) != stored_base:
            raise WorkspaceError("收存恢复与当前改动冲突，收存和当前内容均已保留")
        self.started_site_work = True
        await repo.restore(work, stored_work, index, stored_index, paths)
        return {"restoredStashId": identifier}

    def _paths(self, args: _Arguments) -> list[str]:
        assert isinstance(args, _Paths)
        return list(dict.fromkeys(self.repo.path(path) for path in args.paths))

    @staticmethod
    def _message(args: _Arguments) -> str:
        assert isinstance(args, _Commit)
        message = args.message.strip()
        if not message or any(ord(char) < 32 or ord(char) == 127 for char in message):
            raise WorkspaceError("提交说明须是一行非空文本")
        return message

    async def _diff(self, paths: list[str], left: Tree, right: Tree, staged: bool) -> dict:
        entries = []
        for path in paths:
            before, after = left.get(path), right.get(path)
            if before == after:
                continue
            old = await self.repo.git("cat-file", "blob", before.oid) if before else b""
            new = b""
            if after is not None:
                new = await self.repo.git("cat-file", "blob", after.oid) if staged else (
                    self.repo.workspace / path
                ).read_bytes()
            try:
                old_text, new_text = old.decode("utf-8"), new.decode("utf-8")
            except UnicodeError:
                diff = None
            else:
                diff = "".join(difflib.unified_diff(
                    old_text.splitlines(keepends=True), new_text.splitlines(keepends=True), n=2,
                ))
            entries.append({
                "path": path, "oldMode": before.mode if before else None,
                "newMode": after.mode if after else None, "diff": diff,
            })
        return {"changes": entries}

    async def _invalidate(self) -> UUID:
        self.started_site_work = True
        self.note_file_edit()
        return await self.callbacks.start(self.execution)

    def _artifact(self) -> str | None:
        if not self.repo.vue:
            return None
        try:
            return artifact_digest(self.repo.workspace / "dist")
        except FileNotFoundError:
            raise WorkspaceError("构建没有生成 dist 产物") from None

    def _assert_inputs(self, candidate: Tree) -> None:
        actual = self.repo.work()
        differences = changed(candidate, actual)
        if differences:
            details = []
            for path in differences[:16]:
                expected, observed = candidate.get(path), actual.get(path)
                if expected is None:
                    reason = "未暂存文件"
                elif observed is None:
                    reason = "磁盘缺少文件"
                elif expected.mode != observed.mode:
                    reason = "文件模式不一致"
                else:
                    reason = "文件内容不一致"
                details.append(f"{path}（{reason}）")
            suffix = f"；另有 {len(differences) - 16} 项" if len(differences) > 16 else ""
            raise WorkspaceError("实际验证输入与索引候选不同：" + "、".join(details) + suffix)

    async def _commit(self, head: str | None, base: Tree, message: str) -> dict:
        repo = self.repo
        oid, candidate = await repo.index_tree()
        self._assert_inputs(candidate)
        build = await self._invalidate()
        digest_input = hashlib.sha256()
        for path in sorted(candidate, key=lambda path: path.encode("utf-8")):
            entry = candidate[path]
            digest_input.update(f"{entry.mode} {entry.oid}\t{path}\n".encode())
        await self.validate(digest_input.hexdigest())
        digest = self._artifact()
        await self.callbacks.preflight(self.execution)
        repo.check()
        if (await repo.index_tree())[0] != oid or await repo.head() != head:
            raise WorkspaceError("验证期间 HEAD 或索引已变化，请重新验证")
        self._assert_inputs(candidate)
        if digest != self._artifact():
            raise WorkspaceError("验证期间构建产物已变化，请重新验证")
        commit = head if head and base == candidate else await repo.advance(oid, head, message)
        if await repo.head() != commit or (await repo.index_tree())[0] != oid:
            raise WorkspaceError("提交后的 HEAD 或索引已变化，请重新验证")
        self._assert_inputs(candidate)
        if digest != self._artifact():
            raise WorkspaceError("提交期间构建产物已变化，请重新验证")
        await self.callbacks.complete(self.execution, build, oid, digest)
        self.verified_head, self.verified_digest = commit, digest
        return {"commit": commit, "created": commit != head, "verified": True, "treeOid": oid}

    def note_file_edit(self) -> None:
        self.verified_head = None
        self.verified_digest = None

    async def verified(self) -> bool:
        if self.verified_head is None:
            return False
        self.repo.check()
        return self.verified_head == await self.repo.head() and self.verified_digest == self._artifact()

    async def _stash(self, paths: list[str], base: Tree, index: Tree, work: Tree) -> UUID:
        selected = set(changed(base, index)) | set(changed(index, work))
        paths = sorted(set(paths) & selected)
        if not paths:
            raise WorkspaceError("所选路径没有可收存的改动")
        stored_work = select(work, paths)
        identifier = uuid4()
        await self.repo.write_blobs(stored_work)
        await self.repo.create_stash(identifier, select(base, paths), select(index, paths), stored_work)
        self.started_site_work = True
        try:
            await self.repo.restore(work, base, index, base, paths)
        except (WorkspaceError, OSError) as exc:
            raise WorkspaceError(f"收存已保留为 {identifier}，清理所选路径未完成：{exc}") from None
        return identifier

    async def _rollback(self, revision: str, head: str | None, base: Tree, index: Tree, work: Tree) -> dict:
        if head is None:
            raise WorkspaceError("还没有可恢复的版本")
        history = (await self.repo.git("rev-list", head)).decode().splitlines()
        matches = [oid for oid in history if oid.startswith(revision)]
        if len(matches) != 1:
            raise WorkspaceError("请提供能唯一识别 main 历史版本的提交哈希")
        target = matches[0]
        recent = history[:history.index(self.start_head) + 1] if self.start_head in history else history
        if not rollback_allowed(self.user_message, target, history, current_turn=target in recent):
            raise WorkspaceError("请用户直接指定要恢复的唯一提交哈希，当前改动已保留")
        desired = await self.repo.tree(target)
        await self._invalidate()
        dirty = sorted(set(changed(base, index)) | set(changed(index, work)))
        identifier = await self._stash(dirty, base, index, work) if dirty else None
        paths = changed(base, desired)
        await self.repo.restore(base, desired, base, desired, paths)
        return {"restoredTreeFrom": target, "stashId": str(identifier) if identifier else None, "verified": False}

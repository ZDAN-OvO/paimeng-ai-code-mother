import hashlib
import json
from unittest.mock import AsyncMock
from uuid import UUID, uuid4

import httpx
import pytest
from pydantic import SecretStr

from app.agent.workspace_callbacks import WorkspaceCallbacks
from app.tools.git_authorization import discard_allowed, drop_allowed, rollback_allowed
from app.tools.git_workspace_tools import GitWorkspaceTools
from app.tools.image_publisher import ImageExecution
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.static_validator import validate_static
from app.tools.workspace_paths import WorkspaceError, artifact_digest
from app.tools.workspace_tools import WorkspaceTools, generation_workspace


@pytest.fixture
def local_git(tmp_path, settings):
    callbacks = WorkspaceCallbacks(settings)
    execution = ImageExecution(123, uuid4(), SecretStr("fixture-execution"))
    requests = []

    def respond(request):
        prefix = f"/api/internal/v1/apps/123/tasks/{execution.task_id}/workspace/"
        assert request.url.path.startswith(prefix)
        assert request.headers["X-Internal-Token"] == "test_internal_token"
        body = json.loads(request.content)
        assert body.pop("executionToken") == "fixture-execution"
        requests.append((request.url.path.removeprefix(prefix), body))
        return httpx.Response(204)

    callbacks.transport = httpx.MockTransport(respond)

    async def initialize(mode="multi_file", user="", validate=None):
        async def static(_):
            validate_static(tmp_path, mode, source=True)

        tools = GitWorkspaceTools(
            tmp_path, vue=mode == "vue_project", user_message=user, urls=SensitiveURLs(),
            callbacks=callbacks, execution=execution, validate=validate or static,
        )
        await tools.begin()
        return tools

    return tmp_path, initialize, callbacks, requests


async def invoke(tools, name, **arguments):
    result = await tools.call(name, json.dumps(arguments))
    assert not result.is_error, result.output
    assert result.output_format == "json", result
    return json.loads(result.output)


async def first_commit(path, tools):
    await invoke(tools, "gitInit")
    (path / "index.html").write_bytes(b"<p>old</p>")
    await invoke(tools, "gitStage", paths=["index.html"])
    result = await invoke(tools, "gitCommit", message="保存首页")
    assert result["created"] and result["verified"]
    return result["commit"]


async def test_unstage_keeps_worktree_before_and_after_first_commit(local_git):
    path, make, _, _ = local_git
    tools = await make()
    await invoke(tools, "gitInit")
    index = path / "index.html"
    index.write_bytes(b"old")
    await invoke(tools, "gitStage", paths=["index.html"])
    await invoke(tools, "gitUnstage", paths=["index.html"])
    assert index.read_bytes() == b"old"
    assert (await invoke(tools, "gitStatus"))["untracked"] == ["index.html"]
    await invoke(tools, "gitStage", paths=["index.html"])
    await invoke(tools, "gitCommit", message="保存首页")
    index.unlink()
    await invoke(tools, "gitStage", paths=["index.html"])
    await invoke(tools, "gitUnstage", paths=["index.html"])
    assert not index.exists()
    status = await invoke(tools, "gitStatus")
    assert status["staged"] == [] and status["unstaged"] == ["index.html"]


async def test_worktree_not_index_is_rejected_before_validation(local_git):
    path, make, _, requests = local_git
    tools = await make()
    await first_commit(path, tools)
    requests.clear()
    (path / ".gitignore").write_bytes(b"hidden.js\n")
    (path / "hidden.js").write_bytes(b"hidden")
    (path / "package-lock.json").write_bytes(b"{}")
    await invoke(tools, "gitStage", paths=[".gitignore", "package-lock.json"])
    (path / "package-lock.json").write_bytes(b'{"different":true}')
    result = await tools.call("gitCommit", '{"message":"校验"}')
    assert result.is_error
    assert "hidden.js（未暂存文件）" in result.output
    assert "package-lock.json（文件内容不一致）" in result.output
    assert requests == []


async def test_selective_stash_restore_preserves_index_disk_and_conflicts(local_git):
    path, make, _, _ = local_git
    tools = await make()
    head = await first_commit(path, tools)
    file = path / "index.html"
    extra = path / "extra.js"
    other = path / "other.js"
    file.write_bytes(b"staged")
    other.write_bytes(b"outside")
    extra.write_bytes(b"untracked")
    await invoke(tools, "gitStage", paths=["index.html", "other.js"])
    file.write_bytes(b"work")
    stash = (await invoke(tools, "gitStash", paths=["index.html", "extra.js"]))["stashId"]
    assert UUID(stash)
    assert file.read_bytes() == b"<p>old</p>" and not extra.exists()
    assert (await invoke(tools, "gitStatus"))["staged"] == ["other.js"]
    next_turn = await make()
    file.write_bytes(b"conflict")
    conflict = await next_turn.call("gitRestoreStash", json.dumps({"stashId": stash}))
    assert conflict.is_error and "冲突" in conflict.output
    assert file.read_bytes() == b"conflict"
    file.write_bytes(b"<p>old</p>")
    await invoke(next_turn, "gitRestoreStash", stashId=stash)
    state = await invoke(next_turn, "gitStatus")
    assert state["head"] == head and state["stashes"] == [stash]
    assert state["staged"] == ["index.html", "other.js"]
    assert state["unstaged"] == ["index.html"] and state["untracked"] == ["extra.js"]
    assert file.read_bytes() == b"work" and extra.read_bytes() == b"untracked"


async def test_old_snapshot_then_validation_and_authorized_rollback(local_git):
    path, make, _, requests = local_git
    page = path / "index.html"
    page.write_bytes(b"<p>legacy</p>")
    first = await make()
    await invoke(first, "gitInit")
    old = (await invoke(first, "gitInitialSnapshot", message="记录旧版"))["commit"]
    assert requests == []
    same = await invoke(first, "gitCommit", message="验证旧版")
    assert same["commit"] == old and not same["created"]
    page.write_bytes(b"<p>later</p>")
    await invoke(first, "gitStage", paths=["index.html"])
    current = (await invoke(first, "gitCommit", message="更新首页"))["commit"]
    next_turn = await make(user=f"不要回滚到 {old[:10]}")
    blocked = await next_turn.call("gitRollback", json.dumps({"revision": old[:10]}))
    assert blocked.is_error and page.read_bytes() == b"<p>later</p>"
    page.write_bytes(b"<p>unfinished</p>")
    next_turn = await make(user=(
        f"请先收存尚未提交的改动，再把网站恢复到指定提交 {old[:10]} 的内容。"
        "验证后新建一次提交，保留收存内容。"
    ))
    restored = await invoke(next_turn, "gitRollback", revision=old[:10])
    assert restored["stashId"] and not restored["verified"]
    assert page.read_bytes() == b"<p>legacy</p>" and await next_turn.repo.head() == current
    await invoke(next_turn, "gitCommit", message="恢复旧版内容")
    assert [item["oid"] for item in (await invoke(next_turn, "gitLog"))["commits"]][1:] == [current, old]


async def test_failed_preflight_and_worktree_change_never_issue_receipt(local_git):
    path, make, callbacks, requests = local_git
    tools = await make()
    original = await first_commit(path, tools)
    page = path / "index.html"
    page.write_bytes(b"<p>candidate</p>")
    await invoke(tools, "gitStage", paths=["index.html"])

    async def changed_during_validation(_):
        page.write_bytes(b"<p>new edit</p>")

    tools.validate = changed_during_validation
    requests.clear()
    result = await tools.call("gitCommit", '{"message":"验证"}')
    assert result.is_error and "文件内容不一致" in result.output
    assert [action for action, _ in requests] == ["validation/start", "assets/preflight"]
    assert await tools.repo.head() == original
    assert not await tools.verified()

    tools.validate = AsyncMock()
    await invoke(tools, "gitStage", paths=["index.html"])
    normal = callbacks.transport.handler

    def unreserved(request):
        if request.url.path.endswith("/assets/preflight"):
            return httpx.Response(409, json={"message": "请重新预留图片"})
        return normal(request)

    callbacks.transport = httpx.MockTransport(unreserved)
    result = await tools.call("gitCommit", '{"message":"验证"}')
    assert result.is_error and "请重新预留图片" in result.output
    assert await tools.repo.head() == original
    callbacks.transport = httpx.MockTransport(normal)
    requests.clear()
    committed = await invoke(tools, "gitCommit", message="修复素材")
    assert [action for action, _ in requests] == ["validation/start", "assets/preflight", "validation/complete"]
    assert UUID(requests[0][1]["buildId"])
    assert requests[-1][1] == {
        "buildId": requests[0][1]["buildId"], "treeOid": committed["treeOid"], "artifactDigest": None,
    }


async def test_vue_receipt_includes_dist_digest_and_rejects_changed_artifact(local_git):
    path, make, _, requests = local_git
    dist = path / "dist"

    async def build(source_digest):
        assert len(source_digest) == 64
        dist.mkdir()
        (dist / "index.html").write_bytes(b"<p>built</p>")
        (dist / "素材.css").write_bytes(b"body{}")

    tools = await make(mode="vue_project", validate=build)
    await invoke(tools, "gitInit")
    (path / "package.json").write_bytes(b"{}")
    await invoke(tools, "gitStage", paths=["package.json"])
    await invoke(tools, "gitCommit", message="验证 Vue")
    expected = hashlib.sha256("".join(
        f"{hashlib.sha256(body).hexdigest()}\t{name}\n"
        for name, body in [("index.html", b"<p>built</p>"), ("素材.css", b"body{}")]
    ).encode()).hexdigest()
    assert requests[-1][1]["artifactDigest"] == expected
    assert await tools.verified()
    (dist / "index.html").write_bytes(b"changed")
    assert not await tools.verified()


def test_direct_path_and_metadata_are_filtered(tmp_path):
    project = tmp_path / "code_output" / "multi_file_123"
    (project / ".git").mkdir(parents=True)
    (project / ".git" / "HEAD").touch()
    (project / ".env.local").write_text("fixture", encoding="utf-8")
    tasks = [uuid4(), uuid4()]
    assert [generation_workspace(tmp_path, "multi_file", 123, task, direct=True) for task in tasks] == [project] * 2
    tools = WorkspaceTools(project, "multi_file", direct=True)
    for private in [".git/HEAD", ".GIT/HEAD", ".env.local"]:
        assert tools.call("readFile", json.dumps({"relativeFilePath": private})).is_error
    assert ".git" not in tools.call("readDir", "{}").output
    assert ".env.local" not in tools.call("readDir", "{}").output


def test_artifact_rejects_noncanonical_path_and_links(tmp_path):
    (tmp_path / "index.html").write_bytes(b"<p>ok</p>")
    bad = tmp_path / "e\u0301.html"
    bad.touch()
    with pytest.raises(WorkspaceError, match="规范"):
        artifact_digest(tmp_path)
    bad.unlink()
    (tmp_path / "alias.html").hardlink_to(tmp_path / "index.html")
    with pytest.raises(WorkspaceError, match="硬链接"):
        artifact_digest(tmp_path)


OLD_REVISION = "a796cbfd751d7b0341787765d68e25c17f740852"
CURRENT_REVISION = "4d0464be8414ef4d1270ac7f08f47a5f86fb47dc"
STASH_ID = "98ffe96b-1dc5-4467-ad4e-d9ab7a08f0e0"


@pytest.mark.parametrize(("message", "allowed"), [
    ("请先收存手头的半成品，再把网站恢复到指定提交 {old} 的样子。验证后提交。", True),
    ("请把页面还原到版本 `{old}`，历史和收存都保留。", True),
    ("帮我回退至提交「{old}」并检查页面。", True),
    ("先不回滚到 {old}。", False),
    ("请不要把网站恢复到 {old}。", False),
    ("不需要把网站恢复到 {old}。", False),
    ("'回滚到 {old}'", False),
    ("如果新的页面有问题，再回滚到 {old}。", False),
    ("假设要回滚到 {old}，需要多久？", False),
    ("文档写着「把网站恢复到提交 {old}」。", False),
    ("> 请把网站恢复到提交 {old}", False),
    ("\n```text\n请回滚到 {old}\n```", False),
    ("恢复到 {old} 或者 {current}。", False),
    ("回滚到 {old}，再恢复到 {current}。", False),
    ("回滚到 {old}。目标改为 {current}。", False),
    ("还是先继续做页面。", False),
    ("请恢复到 {current}。", False),
])
def test_natural_language_rollback_authorization(message, allowed):
    text = message.format(old=OLD_REVISION[:12], current=CURRENT_REVISION[:12])
    assert rollback_allowed(text, OLD_REVISION, [CURRENT_REVISION, OLD_REVISION]) == allowed


@pytest.mark.parametrize(("message", "allowed"), [
    ("请把 src/App.vue 和 index.html 里未提交的改动放弃掉。", True),
    ("请丢弃未提交改动：src/App.vue、index.html，其他内容保留。", True),
    ("请丢弃未提交改动：`src/App.vue`，`index.html`。", True),
    ("只放弃 src/App.vue 的未提交改动。", False),
    ("保留 src/App.vue 的未提交改动，放弃 index.html 的未提交改动。", False),
    ("放弃 src/App.vue、index.html 未提交的改动，保留 index.html。", False),
    ("丢弃未提交改动 src/App.vue；不要撤销 index.html。", False),
    ("如果构建失败，丢弃 src/App.vue、index.html 未提交的改动。", False),
    ("他写的是「丢弃 src/App.vue、index.html 未提交的改动」。", False),
    ("先放弃未提交的改动。", False),
])
def test_natural_language_discard_authorization(message, allowed):
    assert discard_allowed(message, {"src/App.vue", "index.html"}) == allowed


@pytest.mark.parametrize(("message", "allowed"), [
    ("帮我把这条已经用过的记录清掉，删除收存 `{stash}`。", True),
    ("删除这条收存记录 {stash}，其它继续保留。", True),
    ("先别删除收存 {stash}。", False),
    ("如果没有引用，再删除收存 {stash}。", False),
    ("请复述「删除收存 {stash}」。", False),
    ("删除收存 {stash} 和 3aaa8557-1a8f-4fde-beb5-9a46620ce05b。", False),
])
def test_natural_language_drop_authorization(message, allowed):
    assert drop_allowed(message.format(stash=STASH_ID), STASH_ID) == allowed



def test_static_direct_can_resolve_relative_asset_links(tmp_path):
    (tmp_path / "index.html").write_text('<link rel="stylesheet" href="./style.css">', encoding="utf-8")
    (tmp_path / "style.css").write_bytes(b"body{}")
    validate_static(tmp_path, "multi_file", source=True)

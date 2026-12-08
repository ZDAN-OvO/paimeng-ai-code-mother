import asyncio
import json
import os
import subprocess
import sys
from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
import pytest

from app.agent.execution_authorizer import ExecutionAuthorizer
from app.agent.responses import FunctionCall
from app.agent.run_registry import RunRegistry
from app.agent.runner import GenerationRunner
from app.api.dependencies import get_history
from app.builder import npm_builder
from app.builder.audit_log import BuildAuditLog
from app.builder.npm_builder import NpmBuilder, _run_container
from app.db.history_repository import HistorySnapshot
from app.main import create_app
from app.tools.external_tools import ExternalTools
from app.tools.sensitive_urls import REDACTED, SensitiveURLs

pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(os.getenv("PAIMENG_TEST_DOCKER") != "1", reason="显式启用受控 Docker 构建测试"),
]

CHECK_SCRIPT = """
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
assert.notEqual(process.getuid(), 0)
for (const name of ['PYTHON_PG_PASSWORD', 'MODEL_API_KEY', 'INTERNAL_API_TOKEN', 'MEMORY_REDIS_URL']) {
  assert.equal(process.env[name], undefined, name)
}
for (const name of ['HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'http_proxy', 'https_proxy', 'all_proxy']) {
  assert.equal(process.env[name], '', name)
}
assert.equal(fs.readFileSync('/workspace/visible.txt', 'utf8'), 'current-task')
assert.equal(fs.existsSync('/workspace/../formal/host-only.txt'), false)
assert.equal(fs.existsSync('/var/run/docker.sock'), false)
assert.deepEqual(Object.keys(os.networkInterfaces()), ['lo'])
const status = fs.readFileSync('/proc/self/status', 'utf8')
assert.match(status, /^NoNewPrivs:\\s+1$/m)
assert.match(status, /^CapEff:\\s+0+$/m)
const mounts = fs.readFileSync('/proc/self/mountinfo', 'utf8').split('\\n')
const root = mounts.find(line => line.split(' ')[4] === '/').split(' ')
assert.ok(root[5].split(',').includes('ro'))
const writableHostMounts = mounts.filter(line => line.split(' ').slice(4, 6).join(' ').startsWith('/workspace '))
assert.equal(writableHostMounts.length, 1)
fs.writeFileSync('/workspace/' + process.argv[2], 'isolated')
"""


async def test_npm_lifecycle_and_build_only_see_task_files_and_safe_env(tmp_path, monkeypatch):
    staging = tmp_path / "code_staging"
    workspace = staging / "current"
    workspace.mkdir(mode=0o700, parents=True)
    monkeypatch.setenv("PAIMENG_WORKSPACE_ROOT", str(tmp_path))
    monkeypatch.setenv("PAIMENG_DOCKER_STAGING_HOST", str(staging))
    formal = tmp_path / "formal"
    formal.mkdir()
    outside = formal / "host-only.txt"
    outside.write_text("outside", encoding="utf-8")
    outside_before = outside.stat()
    (workspace / "visible.txt").write_text("current-task", encoding="utf-8")
    (workspace / "check.cjs").write_text(CHECK_SCRIPT, encoding="utf-8")
    (workspace / "build.cjs").write_text(
        "const fs = require('node:fs');\n"
        "if (!fs.existsSync('fixed.txt')) { console.error('error: fixture needs repair'); process.exit(1); }\n"
        "fs.mkdirSync('dist', {recursive:true}); fs.writeFileSync('dist/index.html', '<html>passed</html>');",
        encoding="utf-8",
    )
    (workspace / "package.json").write_text(json.dumps({
        "name": "fixture",
        "version": "1.0.0",
        "scripts": {
            "postinstall": "node check.cjs lifecycle.txt",
            "build": "node check.cjs build.txt && node build.cjs",
        },
    }), encoding="utf-8")
    lockfile = workspace / "package-lock.json"
    lockfile.write_text(json.dumps({
        "name": "fixture", "version": "1.0.0", "lockfileVersion": 3, "packages": {},
    }), encoding="utf-8")
    lockfile.chmod(0o600)
    if os.name == "posix" and os.geteuid() == 0:
        os.chown(lockfile, 1017, 1018)
    for key in ("PYTHON_PG_PASSWORD", "MODEL_API_KEY", "INTERNAL_API_TOKEN", "MEMORY_REDIS_URL"):
        monkeypatch.setenv(key, "host-fixture")

    execute_docker = npm_builder._docker
    networks = []
    task_id = uuid4()

    async def inspect_then_run(args, log):
        if args[0] == "start":
            inspected = subprocess.run(
                ["docker", "inspect", args[-1]], capture_output=True, check=True,
            )
            [container] = json.loads(inspected.stdout)
            assert container["Config"]["Labels"]["paimeng.task_id"] == str(task_id)
            host = container["HostConfig"]
            [mount] = host["Mounts"]
            assert mount["Type"] == "bind" and mount["Target"] == "/workspace"
            assert os.path.normcase(mount["Source"]) == os.path.normcase(str(workspace))
            assert host["PidsLimit"] == 128 and host["Memory"] == 768 * 1024 * 1024
            networks.append(host["NetworkMode"])
        return await execute_docker(args, log)

    monkeypatch.setattr(npm_builder, "_docker", inspect_then_run)
    builder = NpmBuilder(task_id=task_id)
    first = await builder.build(workspace)
    assert not first.success and first.step == "build", first
    assert "fixture needs repair" in first.log
    assert (workspace / "lifecycle.txt").read_text(encoding="utf-8") == "isolated"
    assert (workspace / "build.txt").read_text(encoding="utf-8") == "isolated"
    assert not (workspace / "dist" / "index.html").exists()

    (workspace / "fixed.txt").touch()
    second = await builder.build(workspace)
    assert second.success, second
    assert (workspace / "dist" / "index.html").read_text(encoding="utf-8") == "<html>passed</html>"
    assert outside.read_text(encoding="utf-8") == "outside"
    outside_after = outside.stat()
    assert (outside_after.st_mode, outside_after.st_uid, outside_after.st_gid) == (
        outside_before.st_mode, outside_before.st_uid, outside_before.st_gid,
    )
    assert networks == ["bridge", "none", "none", "none"]


async def test_timeout_removes_container_and_its_child_processes(tmp_path, monkeypatch):
    container_id = uuid4()
    monkeypatch.setattr("app.builder.npm_builder.uuid4", lambda: container_id)
    result = await _run_container(
        tmp_path, "build", ["node", "-e", "require('node:child_process').spawn('sleep',['30']); setInterval(()=>{},50)"],
        3,
    )
    assert not result.success and "超过 3 秒" in result.log
    check = subprocess.run(
        ["docker", "ps", "-aq", "--filter", f"name=paimeng-npm-{container_id.hex}"],
        capture_output=True, check=True,
    )
    assert not check.stdout.strip()


async def test_container_diagnostics_redacted_and_daemon_logs_disabled(tmp_path, monkeypatch):
    signed = "https://private-gateway.example/object?synthetic=private-value"
    urls = SensitiveURLs()
    urls.register(signed)
    execute_docker = npm_builder._docker
    daemon_logs = []

    async def read_after_attach(args, log):
        code = await execute_docker(args, log)
        if args[0] == "start":
            inspected = subprocess.run(["docker", "inspect", args[-1]], capture_output=True, check=True)
            [container] = json.loads(inspected.stdout)
            assert container["HostConfig"]["LogConfig"]["Type"] == "none"
            daemon_logs.append(subprocess.run(["docker", "logs", args[-1]], capture_output=True, check=False))
        return code

    monkeypatch.setattr(npm_builder, "_docker", read_after_attach)
    (tmp_path / "log.cjs").write_text(
        r"process.stdout.write('x'.repeat(12000) + '\n');"
        f"process.stderr.write('error: fixture {signed}'); process.exitCode = 1",
        encoding="utf-8",
    )
    audit = BuildAuditLog(urls)
    result = await _run_container(tmp_path, "build", ["node", "log.cjs"], 60, sensitive_urls=urls, audit_log=audit)
    assert not result.success and result.step == "build"
    assert f"error: fixture {REDACTED}" in result.log and signed not in result.log
    assert "x" * 1001 not in result.log
    detail = audit.detail("build")
    assert "x" * 12_000 in detail["log"] and f"error: fixture {REDACTED}" in detail["log"]
    assert signed not in detail["log"] and not detail["truncated"]
    [docker_logs] = daemon_logs
    assert docker_logs.returncode != 0 and b"does not support reading" in docker_logs.stderr
    assert signed.encode() not in docker_logs.stdout + docker_logs.stderr


async def test_cancel_recovers_a_real_container_after_builder_process_is_killed(tmp_path, settings, monkeypatch):
    task_id = uuid4()
    decoy = f"cancellation-foreign-{uuid4().hex}"
    child_code = """
import asyncio
import sys
from pathlib import Path
from uuid import UUID

from app.builder import npm_builder

execute_docker = npm_builder._docker_output

async def report_ready(arguments, push):
    seen = b''
    def observe(chunk):
        nonlocal seen
        if arguments[0] == 'start' and seen is not None:
            seen += chunk
            if b'paimeng-build-started' in seen:
                print('paimeng-build-started', flush=True)
                seen = None
        push(chunk)
    return await execute_docker(arguments, observe)

npm_builder._docker_output = report_ready
asyncio.run(npm_builder._run_container(
    Path(sys.argv[1]), 'build',
    ['node', '-e', "console.log('paimeng-build-started'); setInterval(() => {}, 1000)"],
    60, task_id=UUID(sys.argv[2]),
))
"""
    child = await asyncio.create_subprocess_exec(
        sys.executable, "-c", child_code, str(tmp_path), str(task_id),
        stdout=asyncio.subprocess.PIPE,
    )
    try:
        assert (await asyncio.wait_for(child.stdout.readline(), 20)).strip() == b"paimeng-build-started"
        [active] = await npm_builder._task_containers(task_id)
        child.kill()
        await asyncio.wait_for(child.wait(), 5)
        assert await npm_builder._task_containers(task_id) == [active]

        # Docker 按标签值精确匹配，共享任务 ID 前缀的容器也不会被清理。
        subprocess.run(
            ["docker", "create", "--name", decoy, "--label", f"paimeng.task_id={task_id}-other",
             "--network=none", npm_builder.NODE_IMAGE],
            capture_output=True, check=True, timeout=10,
        )
        app = create_app(settings)
        app.state.settings = settings
        app.state.runs = RunRegistry()
        path = f"/internal/v1/generation/runs/{task_id}/cancel"
        docker = npm_builder._docker

        async def fail_remove(arguments, log):
            if arguments[0] == "rm":
                return 1
            return await docker(arguments, log)

        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://test",
            headers={"X-Internal-Token": settings.internal_api_token.get_secret_value()},
        ) as client:
            with monkeypatch.context() as fail:
                fail.setattr(npm_builder, "_docker", fail_remove)
                assert (await client.post(path)).json() == {"status": "pending"}
                assert await npm_builder._task_containers(task_id) == [active]
            assert (await client.post(path)).json() == {"status": "stopped"}
            assert (await client.post(path)).json() == {"status": "stopped"}
        assert await npm_builder._task_containers(task_id) == []
        assert subprocess.run(
            ["docker", "inspect", decoy], capture_output=True, timeout=10,
        ).returncode == 0
    finally:
        if child.returncode is None:
            child.kill()
            await child.wait()
        await npm_builder.stop_task_containers(task_id)
        subprocess.run(["docker", "rm", "--force", decoy], capture_output=True, timeout=10)


async def test_cancel_running_vue_waits_for_real_build_container_exit(tmp_path, settings, make_message, monkeypatch):
    task_id = uuid4()
    workspace = tmp_path / "code_staging" / "vue_project_123" / str(task_id)
    workspace.mkdir(parents=True)
    (workspace / "package.json").write_text(json.dumps({
        "name": "cancellation-fixture", "version": "1.0.0", "scripts": {"build": "node build.cjs"},
    }), encoding="utf-8")
    (workspace / "build.cjs").write_text(
        "console.log('paimeng-build-running'); setInterval(() => {}, 1000)", encoding="utf-8",
    )

    entered = asyncio.Event()
    execute_docker = npm_builder._docker_output

    async def tap_start(arguments, push):
        seen = bytearray()

        def observe(chunk):
            if arguments[0] == "start" and not entered.is_set():
                seen.extend(chunk)
                if b"paimeng-build-running" in seen:
                    entered.set()
            push(chunk)

        return await execute_docker(arguments, observe)

    monkeypatch.setattr(npm_builder, "_docker_output", tap_start)

    class Model:
        token_count = staticmethod(len)

        async def stream(self, turn, _items, schemas):
            assert schemas is not None, "取消期间不得发起总结"
            turn.calls[0] = FunctionCall("exit", "exit", "{}")
            yield ""

    app = create_app(settings)
    app.state.settings = settings
    app.state.runs = RunRegistry()
    app.state.execution_authorizer = ExecutionAuthorizer(
        settings, transport=httpx.MockTransport(lambda _: httpx.Response(204)),
    )
    app.state.generation = GenerationRunner(
        Model(), tmp_path, 10_000, ExternalTools(settings), max_tool_calls=settings.max_tool_calls,
    )
    history = AsyncMock()
    user = make_message(20)
    history.start_generation.return_value = user
    history.load_context.return_value = HistorySnapshot(1, [user])
    app.dependency_overrides[get_history] = lambda: history
    path = "/internal/v1/generation/runs"
    try:
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app), base_url="http://test",
            headers={"X-Internal-Token": settings.internal_api_token.get_secret_value()},
        ) as client, asyncio.TaskGroup() as group:
            run = group.create_task(client.post(path, json={
                "appId": "123", "userId": "456", "taskId": str(task_id), "codeGenType": "vue_project",
                "message": "生成页面", "executionToken": "fixture-execution",
            }))
            await asyncio.wait_for(entered.wait(), 30)
            assert len(await npm_builder._task_containers(task_id)) == 1
            assert (await client.post(f"{path}/{task_id}/cancel")).json() == {"status": "pending"}
            response = await asyncio.wait_for(run, 5)
        assert response.status_code == 200
        event, data = response.text.strip().split("\n\n")[-1].splitlines()
        assert event == "event: cancelled"
        cancelled = json.loads(data.removeprefix("data: "))
        assert cancelled["buildResult"] is None
        build = cancelled["processRecord"]["items"][-1]
        assert build["kind"] == "build" and build["status"] == "cancelled"
        assert build["summary"] == "已停止" and build["hasDetail"] is False and build["detail"] is None
        assert await npm_builder._task_containers(task_id) == []
        assert workspace.is_dir()
    finally:
        await npm_builder.stop_task_containers(task_id)


async def test_direct_vue_checks_the_real_mount_and_shadows_private_paths(tmp_path, monkeypatch):
    import hashlib
    from pathlib import Path

    from app.builder.direct_mounts import host_source
    from app.tools.local_git import LocalGit

    workspace = tmp_path / "code_output" / "vue_project_123"
    workspace.mkdir(parents=True)
    monkeypatch.setenv("PAIMENG_WORKSPACE_ROOT", str(tmp_path))
    monkeypatch.setenv("PAIMENG_DOCKER_OUTPUT_HOST", str(workspace.parent))
    (workspace / ".env.local").write_bytes(b"synthetic private data")
    (workspace / "nested" / ".aws").mkdir(parents=True)
    (workspace / "nested" / ".aws" / "credentials").write_bytes(b"synthetic private data")
    (workspace / "package.json").write_text(json.dumps({
        "name": "direct-fixture", "version": "1.0.0", "scripts": {"build": "node build.cjs"},
    }), encoding="utf-8")
    lock = json.dumps({
        "name": "direct-fixture", "version": "1.0.0", "lockfileVersion": 3,
        "packages": {"": {"name": "direct-fixture", "version": "1.0.0"}},
    }).encode()
    (workspace / "package-lock.json").write_bytes(lock)
    (workspace / "build.cjs").write_text("""
const assert = require('node:assert/strict')
const fs = require('node:fs')
assert.equal(fs.existsSync('.git/config'), false)
assert.equal(fs.readFileSync('.env.local', 'utf8'), '')
assert.equal(fs.existsSync('nested/.aws/credentials'), false)
assert.throws(() => fs.writeFileSync('package.json', 'corrupt'), /EROFS|EACCES/)
fs.writeFileSync('node_modules/from-build', 'dependency cache')
assert.throws(() => fs.writeFileSync('from-build', 'corrupt'), /EROFS|EACCES/)
fs.writeFileSync('dist/index.html', '<p>direct</p>')
""", encoding="utf-8")
    repo = LocalGit(workspace, vue=True)
    await repo.init()
    digest = hashlib.sha256()
    tree = repo.work()
    for relative in sorted(tree, key=lambda path: path.encode("utf-8")):
        entry = tree[relative]
        digest.update(f"{entry.mode} {entry.oid}\t{relative}\n".encode())
    assert Path(host_source(workspace, workspace)) == workspace

    task_id = uuid4()
    result = await NpmBuilder(task_id=task_id).build(workspace, source_digest=digest.hexdigest())
    assert result.success, result
    assert (workspace / "package-lock.json").read_bytes() == lock
    assert (workspace / "dist" / "index.html").read_bytes() == b"<p>direct</p>"
    assert repo.work() == tree
    assert await npm_builder.stop_task_containers(task_id)
    result = await NpmBuilder(task_id=task_id).build(workspace, source_digest="0" * 64)
    assert not result.success and "容器读取的源码" in result.log
    assert not (workspace / "dist" / "index.html").exists()


async def test_direct_build_cancellation_waits_for_docker(tmp_path, monkeypatch):
    import hashlib

    from app.tools.local_git import LocalGit

    workspace = tmp_path / "code_output" / "vue_project_123"
    workspace.mkdir(parents=True)
    monkeypatch.setenv("PAIMENG_WORKSPACE_ROOT", str(tmp_path))
    monkeypatch.setenv("PAIMENG_DOCKER_OUTPUT_HOST", str(workspace.parent))
    (workspace / "package.json").write_text(json.dumps({
        "name": "cancel-direct", "version": "1.0.0", "scripts": {"build": "node build.cjs"},
    }), encoding="utf-8")
    (workspace / "package-lock.json").write_text(json.dumps({
        "name": "cancel-direct", "version": "1.0.0", "lockfileVersion": 3, "packages": {},
    }), encoding="utf-8")
    (workspace / "build.cjs").write_text(
        "console.log('direct-build-running'); setInterval(() => {}, 1000)", encoding="utf-8",
    )
    repo = LocalGit(workspace, vue=True)
    await repo.init()
    tree = repo.work()
    digest = hashlib.sha256()
    for relative, entry in sorted(tree.items()):
        digest.update(f"{entry.mode} {entry.oid}\t{relative}\n".encode())
    task_id = uuid4()
    running = asyncio.Event()
    execute_docker = npm_builder._docker_output

    async def watch(arguments, push):
        seen = bytearray()

        def observe(chunk):
            if arguments[0] == "start" and not running.is_set():
                seen.extend(chunk)
                if b"direct-build-running" in seen:
                    running.set()
            push(chunk)

        return await execute_docker(arguments, observe)

    monkeypatch.setattr(npm_builder, "_docker_output", watch)
    build = asyncio.create_task(NpmBuilder(task_id=task_id).build(workspace, source_digest=digest.hexdigest()))
    waiter = asyncio.create_task(running.wait())
    try:
        done, _ = await asyncio.wait({waiter, build}, timeout=70, return_when=asyncio.FIRST_COMPLETED)
        assert waiter in done, build.result() if build.done() else "未观测到构建容器开始运行"
        assert len(await npm_builder._task_containers(task_id)) == 1
        build.cancel()
        with pytest.raises(asyncio.CancelledError):
            await build
        assert await npm_builder._task_containers(task_id) == []
        assert repo.work() == tree and not (workspace / "dist" / "index.html").exists()
    finally:
        for pending in (build, waiter):
            pending.cancel()
        await asyncio.gather(build, waiter, return_exceptions=True)
        await npm_builder.stop_task_containers(task_id)

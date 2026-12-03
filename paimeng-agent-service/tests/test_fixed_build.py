import asyncio
import hashlib
import json
from unittest.mock import AsyncMock
from uuid import UUID, uuid4

import httpx
import pytest

from app.builder import fixed_build
from app.builder.fixed_build import BuildRequest, FixedBuilds
from app.main import create_app
from app.tools.source_client import SourceClient

URL = "/internal/v1/generation/builds"


@pytest.fixture
async def service(settings, tmp_path):
    settings.paimeng_workspace_root = tmp_path
    root = settings.source_build_root
    root.mkdir()
    app = create_app(settings)
    app.state.settings = settings
    callbacks = []

    async def java(request):
        body = json.loads(request.content)
        assert request.url.path.endswith("/build-result")
        assert request.headers["X-Task-Execution-Token"] == "synthetic-build-token"
        assert request.headers["X-Internal-Token"] == settings.internal_api_token.get_secret_value()
        callbacks.append(body)
        return httpx.Response(204)

    registry = FixedBuilds(settings, SourceClient(settings, transport=httpx.MockTransport(java)))
    app.state.source_builds = registry
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://python.test",
        headers={"X-Internal-Token": settings.internal_api_token.get_secret_value()},
    ) as client:
        yield client, registry, root, callbacks
    await registry.close()


def _request(root, mode="multi_file", *, phase="build", **extra):
    build_id = str(uuid4())
    folder = root / build_id
    source = folder / "input"
    source.mkdir(parents=True)
    (folder / "output").mkdir()
    (folder / "work").mkdir()
    request = {
        "appId": "123", "taskId": str(uuid4()), "workspaceGeneration": 3,
        "buildId": build_id, "commitId": "a" * 40, "codeGenType": mode, "phase": phase,
        "directoryId": build_id, "executionToken": "synthetic-build-token", "inputHash": "b" * 64, **extra,
    }
    return request, source, folder / "output"


async def _finish(registry, body):
    entry = registry.entries[UUID(body["buildId"])]
    await asyncio.wait_for(asyncio.shield(entry.driver), 5)
    assert entry.reported


@pytest.mark.parametrize("mode", ["html", "multi_file"])
async def test_build_endpoint_publishes_only_fixed_source_and_replays_same_request(service, mode):
    client, registry, root, callbacks = service
    request, source, output = _request(root, mode)
    html = b'<link rel="stylesheet" href="assets/site.css"><p>fixed commit</p>'
    (source / "index.html").write_bytes(html)
    (source / ".gitignore").write_text("dist/\n", encoding="utf-8")
    (source / "assets").mkdir()
    (source / "assets/site.css").write_bytes(b"body { color: orange; }")

    assert (await client.post(URL, headers={"X-Internal-Token": "bad-token"}, json=request)).status_code == 401
    assert (await client.post(URL, json=request)).status_code == 202
    assert (await client.post(URL, json={**request, "commitId": "c" * 40})).status_code == 409
    await _finish(registry, request)
    assert (await client.post(URL, json=request)).status_code == 202

    assert (output / "index.html").read_bytes() == html
    assert (output / "assets/site.css").read_bytes() == (source / "assets/site.css").read_bytes()
    assert (source / "index.html").read_bytes() == html
    assert not (output / ".gitignore").exists() and (source / ".gitignore").exists()
    assert {path.name for path in source.parent.iterdir()} == {"input", "output", "work"}
    assert {path.name for path in (source.parent / "work").iterdir()} == {"execution.lock", "execution.json"}
    assert callbacks == [{
        "workspaceGeneration": 3, "buildId": request["buildId"], "commitId": request["commitId"],
        "inputHash": request["inputHash"], "status": "succeeded", "environment": {"staticValidatorVersion": "1"},
    }]


@pytest.mark.parametrize(("condition", "error"), [
    ("no-lock", "NPM_LOCKFILE_REQUIRED"), ("wrong-lock", "NPM_LOCKFILE_HASH_MISMATCH"),
    ("registry", "NPM_SOURCE_NOT_ALLOWED"), ("credentials", "NPM_CONFIG_NOT_ALLOWED"),
    ("wrong-environment", "BUILD_ENVIRONMENT_UNAVAILABLE"), ("no-proxy", "NPM_PROXY_UNAVAILABLE"),
])
async def test_versioned_vue_fails_closed(service, condition, error, monkeypatch):
    client, registry, root, callbacks = service
    request, source, output = _request(root, "vue_project")

    async def no_container(*_args, **_kwargs):
        raise AssertionError("校验失败时不得启动 npm 容器")

    monkeypatch.setattr("app.builder.fixed_npm._run_container", no_container)
    manifest = {"name": "fixture", "version": "1.0.0"}
    if condition == "registry":
        manifest["dependencies"] = {"fixture": "https://other.test/npm/fixture.tgz"}
    (source / "package.json").write_text(json.dumps(manifest), encoding="utf-8")
    if condition == "credentials":
        (source / ".npmrc").write_text("//registry.npmjs.org/:_authToken=fake-token", encoding="utf-8")
    if condition == "wrong-environment":
        request["environment"] = {"nodeImage": "unavailable-fixture"}
    if condition in {"wrong-lock", "no-proxy"}:
        lock = b'{"lockfileVersion":3,"packages":{"":{}}}'
        (source / "package-lock.json").write_bytes(lock)
        request["lockfileSha256"] = "f" * 64 if condition == "wrong-lock" else hashlib.sha256(lock).hexdigest()

    assert (await client.post(URL, json=request)).status_code == 202
    await _finish(registry, request)

    assert callbacks[0]["status"] == "failed"
    assert callbacks[0]["errorCode"] == error
    assert not list(output.iterdir())


async def test_shared_execution_lock_prevents_second_registry_from_running_or_claiming_stop(service, monkeypatch):
    client, registry, root, callbacks = service
    body, source, output = _request(root)
    (source / "index.html").write_text("<p>shared</p>", encoding="utf-8")
    started = asyncio.Event()
    release = asyncio.Event()
    execute = fixed_build._execute

    async def hold(*args):
        started.set()
        await release.wait()
        await execute(*args)

    monkeypatch.setattr(fixed_build, "_execute", hold)
    other = FixedBuilds(registry.settings, registry.source)
    request = BuildRequest.model_validate(body)
    try:
        assert (await client.post(URL, json=body)).status_code == 202
        await asyncio.wait_for(started.wait(), 5)
        assert other.launch(request)
        await asyncio.wait_for(other.entries[request.buildId].driver, 5)
        assert await other.cancel(request.buildId) == "pending"
        assert not callbacks and not list(output.iterdir())
    finally:
        release.set()
        await other.close()
    await _finish(registry, body)
    assert len(callbacks) == 1
    assert await other.cancel(request.buildId) == "stopped"


async def test_restarted_registry_only_stops_orphan_on_recorded_daemon(service, monkeypatch):
    _, registry, root, callbacks = service
    body, source, _ = _request(root, "vue_project")
    request = BuildRequest.model_validate(body)
    work = source.parent / "work"
    fixed_build._store(work, {"key": fixed_build._request_key(request), "daemon": "original-daemon"})
    identify = AsyncMock(return_value="different-daemon")
    stop = AsyncMock(return_value=True)
    monkeypatch.setattr(fixed_build, "docker_daemon_id", identify)
    monkeypatch.setattr(fixed_build, "stop_build_containers", stop)

    assert await registry.cancel(request.buildId) == "pending"
    await registry.stop_checks[request.buildId]
    stop.assert_not_awaited()
    assert not fixed_build._state(work).get("cancelled")
    assert not registry.launch(request)

    identify.return_value = "original-daemon"
    assert await registry.cancel(request.buildId) == "pending"
    await registry.stop_checks[request.buildId]
    assert await registry.cancel(request.buildId) == "stopped"
    stop.assert_awaited_once_with(request.buildId)
    assert not callbacks


async def test_restarted_registry_replays_same_result_without_rebuilding(service, monkeypatch):
    client, registry, root, callbacks = service
    body, source, output = _request(root)
    (source / "index.html").write_text("<p>original</p>", encoding="utf-8")
    rejected_delivery = AsyncMock(return_value=False)
    with monkeypatch.context() as initial:
        initial.setattr(registry.source, "report_build", rejected_delivery)
        assert (await client.post(URL, json=body)).status_code == 202
        await registry.entries[UUID(body["buildId"])].driver
    assert not callbacks
    result = rejected_delivery.await_args.args[1]
    assert result["status"] == "succeeded"
    assert (output / "index.html").read_text(encoding="utf-8") == "<p>original</p>"

    started_again = AsyncMock(side_effect=AssertionError("持久化结果重发不应重新执行构建"))
    monkeypatch.setattr(fixed_build, "_execute", started_again)
    restarted = FixedBuilds(registry.settings, registry.source)
    request = BuildRequest.model_validate(body)
    assert restarted.launch(request)
    await _finish(restarted, body)
    started_again.assert_not_awaited()
    assert callbacks == [{**result, "workspaceGeneration": body["workspaceGeneration"]}]

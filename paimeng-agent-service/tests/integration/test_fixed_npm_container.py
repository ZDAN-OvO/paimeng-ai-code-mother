import asyncio
import base64
import hashlib
import io
import json
import os
import subprocess
import tarfile
from uuid import UUID, uuid4

import httpx
import pytest

from app.builder import fixed_npm, npm_builder
from app.builder.fixed_build import FixedBuilds
from app.builder.prepare_legacy_vue import prepare_legacy_vue
from app.main import create_app
from app.tools.source_client import SourceClient

pytestmark = [
    pytest.mark.integration,
    pytest.mark.skipif(os.getenv("PAIMENG_TEST_DOCKER") != "1", reason="显式启用受控 Docker 构建测试"),
]

URL = "/internal/v1/generation/builds"
NGINX_IMAGE = "nginx:1.30.8-alpine"


def _docker(*args, check=True, timeout=30):
    return subprocess.run(["docker", *args], check=check, capture_output=True, text=True, timeout=timeout)


@pytest.fixture
def proxy(settings, tmp_path):
    if _docker("image", "inspect", npm_builder.NODE_IMAGE, check=False).returncode != 0:
        pulled = _docker("pull", npm_builder.NODE_IMAGE, check=False, timeout=180)
        assert pulled.returncode == 0, pulled.stderr

    slug = f"paimeng-npm-test-{uuid4().hex[:10]}"
    network, egress, registry, proxy_name = (f"{slug}-{suffix}" for suffix in ("inner", "egress", "registry", "proxy"))
    content = tmp_path / "registry"
    content.mkdir()
    (content / "fixture" / "-").mkdir(parents=True)
    tarball = content / "fixture" / "-" / "fixture-1.0.0.tgz"
    package = {
        "name": "fixture", "version": "1.0.0", "main": "index.js",
        "scripts": {"postinstall": "node lifecycle.cjs"},
    }
    lifecycle = (
        "const assert = require('node:assert/strict');"
        "assert.deepEqual(Object.keys(require('node:os').networkInterfaces()), ['lo']);"
        "assert.equal(process.env.HTTPS_PROXY, '');"
        "require('node:fs').writeFileSync('installed.txt', 'lifecycle-offline');"
    )
    with tarfile.open(tarball, "w:gz") as archive:
        for name, text in {
            "package.json": json.dumps(package), "index.js": "module.exports = 'synthetic dependency';",
            "lifecycle.cjs": lifecycle,
        }.items():
            data = text.encode()
            item = tarfile.TarInfo(f"package/{name}")
            item.size = len(data)
            archive.addfile(item, io.BytesIO(data))
    sha512 = base64.b64encode(hashlib.sha512(tarball.read_bytes()).digest()).decode()
    metadata = {
        "name": "fixture", "dist-tags": {"latest": "1.0.0"},
        "versions": {"1.0.0": {**package, "dist": {
            "tarball": "https://registry.npmjs.org/fixture/-/fixture-1.0.0.tgz",
            "integrity": f"sha512-{sha512}",
        }}},
    }
    (content / "fixture.json").write_text(json.dumps(metadata), encoding="utf-8")
    registry_config = tmp_path / "registry.conf"
    registry_config.write_text(
        'events {} http { server { listen 80; root /fixtures;'
        ' location = /fixture { try_files /fixture.json =404; } } }', encoding="utf-8",
    )
    proxy_config = tmp_path / "proxy.conf"
    proxy_config.write_text(
        f'events {{}} http {{ server {{ listen 8080; location / {{ limit_except GET {{ deny all; }}'
        f' proxy_set_header Authorization ""; proxy_set_header Cookie ""; proxy_pass http://{registry}; }} }} }}',
        encoding="utf-8",
    )
    settings.paimeng_npm_build_network = network
    settings.paimeng_npm_proxy_container = proxy_name
    settings.paimeng_npm_proxy_url = "http://fixture-proxy:8080"

    try:
        _docker("network", "create", "--internal", "--opt", "com.docker.network.bridge.gateway_mode_ipv4=isolated", network)
        _docker("network", "create", egress)
        _docker(
            "create", "--name", registry, "--network", egress,
            "--mount", f"type=bind,source={content},target=/fixtures,readonly",
            "--mount", f"type=bind,source={registry_config},target=/etc/nginx/nginx.conf,readonly", NGINX_IMAGE,
        )
        _docker("start", registry)
        _docker(
            "create", "--name", proxy_name, "--network", egress,
            "--mount", f"type=bind,source={proxy_config},target=/etc/nginx/nginx.conf,readonly", NGINX_IMAGE,
        )
        _docker("network", "connect", network, proxy_name)
        _docker("start", proxy_name)
        [details] = json.loads(_docker("inspect", registry).stdout)
        yield details["NetworkSettings"]["Networks"][egress]["IPAddress"]
    finally:
        _docker("rm", "--force", proxy_name, registry, check=False)
        _docker("network", "rm", network, egress, check=False)


def _source(root, phase, task_id, *, lock=None, build_script=None):
    build_id = str(uuid4())
    source = root / build_id / "input"
    source.mkdir(parents=True)
    (source.parent / "work").mkdir()
    (source.parent / "output").mkdir()
    manifest = {
        "name": "synthetic-app", "version": "1.0.0", "dependencies": {"fixture": "1.0.0"},
        "scripts": {"build": "node build.cjs"},
    }
    (source / "package.json").write_text(json.dumps(manifest), encoding="utf-8")
    (source / "build.cjs").write_text(build_script or """
const assert = require('node:assert/strict');
const fs = require('node:fs');
assert.deepEqual(Object.keys(require('node:os').networkInterfaces()), ['lo']);
assert.equal(require('fixture'), 'synthetic dependency');
assert.equal(fs.readFileSync('node_modules/fixture/installed.txt', 'utf8'), 'lifecycle-offline');
fs.mkdirSync('dist');
fs.writeFileSync('dist/index.html', '<p>build passed</p>');
""", encoding="utf-8")
    request = {
        "appId": "123", "taskId": task_id, "workspaceGeneration": 8, "buildId": build_id, "commitId": "a" * 40,
        "phase": phase, "codeGenType": "vue_project", "directoryId": build_id,
        "executionToken": "synthetic-execution", "inputHash": "b" * 64,
    }
    if lock is not None:
        (source / "package-lock.json").write_bytes(lock)
        request["lockfileSha256"] = hashlib.sha256(lock).hexdigest()
    return request, source, source.parent / "output"


async def _done(registry, request):
    entry = registry.entries[UUID(request["buildId"])]
    await asyncio.wait_for(asyncio.shield(entry.driver), 45)
    assert entry.reported
    return entry.result


async def test_legacy_vue_offline_precheck_uses_real_fixed_build_and_preserves_source(settings, tmp_path, proxy):
    _, source, _ = _source(tmp_path, "prepare", str(uuid4()))
    (source / "empty").mkdir()
    script = source / "build.cjs"
    script.write_bytes(script.read_bytes() + b"\nassert.equal(fs.existsSync('empty'), false);\n")
    for name in ("node_modules", "dist", ".cache", ".vite"):
        (source / name).mkdir()
        (source / name / "old").write_bytes(b"ignored-generated-file")
    original = {path.relative_to(source).as_posix(): path.read_bytes() for path in source.rglob("*") if path.is_file()}
    output = tmp_path / "123"
    manifest = await prepare_legacy_vue("123", source, output, settings)
    assert {path.name for path in output.iterdir()} == {"manifest.json", "package-lock.json"}
    assert json.loads((output / "manifest.json").read_text(encoding="utf-8")) == manifest
    lock = (output / "package-lock.json").read_bytes()
    digest = hashlib.sha256(lock).hexdigest()
    assert manifest == {
        "version": 1, "appId": "123", "image": npm_builder.NODE_IMAGE, "lockSha256": digest,
        "sourceFiles": {name: hashlib.sha256(original[name]).hexdigest() for name in ("package.json", "build.cjs")},
        "buildInputFiles": {**manifest["sourceFiles"], "package-lock.json": digest},
        "buildArtifactFiles": {"index.html": hashlib.sha256(b"<p>build passed</p>").hexdigest()},
    }
    assert json.loads(lock)["packages"]["node_modules/fixture"]["resolved"].startswith("https://registry.npmjs.org/")
    assert {path.relative_to(source).as_posix(): path.read_bytes() for path in source.rglob("*") if path.is_file()} == original

    # 已有受信锁也需实构建，原始字节和其指纹保持独立。
    (source / "package-lock.json").write_bytes(lock + b"\n")
    another = await prepare_legacy_vue("456", source, tmp_path / "456", settings)
    assert another["sourceFiles"]["package-lock.json"] == hashlib.sha256(lock + b"\n").hexdigest()
    assert another["buildInputFiles"]["package-lock.json"] == digest
    assert (source / "package-lock.json").read_bytes() == lock + b"\n"
    assert another["buildArtifactFiles"] == manifest["buildArtifactFiles"]

    # 旧锁若包含未授权的 registry，不得删锁后用新依赖掩盖问题。
    (source / "package-lock.json").write_bytes(lock.replace(b"https://registry.npmjs.org/", b"https://outside.invalid/"))
    with pytest.raises(fixed_npm.FixedBuildError, match="NPM_SOURCE_NOT_ALLOWED"):
        await prepare_legacy_vue("789", source, tmp_path / "789", settings)
    assert not (tmp_path / "789").exists()


async def test_fixed_vue_uses_real_proxy_offline_scripts_and_build_id_cancel(settings, tmp_path, proxy, monkeypatch):
    root = tmp_path / "builds"
    root.mkdir()
    settings.paimeng_source_build_root = root
    task_id = str(uuid4())
    callbacks = {}

    def java(request):
        body = json.loads(request.content)
        assert request.url.path == f"/api/internal/v1/source/apps/123/tasks/{task_id}/build-result"
        assert request.headers["X-Task-Execution-Token"] == "synthetic-execution"
        assert body["workspaceGeneration"] == 8
        callbacks[body["buildId"]] = body
        return httpx.Response(204)

    registry = FixedBuilds(settings, SourceClient(settings, transport=httpx.MockTransport(java)))
    app = create_app(settings)
    app.state.settings = settings
    app.state.source_builds = registry
    calls = []
    run_container = fixed_npm._run_container

    async def record(workspace, step, command, timeout, **kwargs):
        calls.append((step, command, kwargs.get("proxy_network"), kwargs["build_id"]))
        return await run_container(workspace, step, command, timeout, **kwargs)

    monkeypatch.setattr(fixed_npm, "_run_container", record)
    build_entered = asyncio.Event()
    docker_output = npm_builder._docker_output

    async def tap(arguments, push):
        seen = bytearray()

        def observe(chunk):
            if arguments[0] == "start" and not build_entered.is_set():
                seen.extend(chunk)
                if b"synthetic-cancel-started" in seen:
                    build_entered.set()
            push(chunk)

        return await docker_output(arguments, observe)

    monkeypatch.setattr(npm_builder, "_docker_output", tap)
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://python.test",
        headers={"X-Internal-Token": settings.internal_api_token.get_secret_value()},
    ) as client:
        try:
            prepared, prepare_input, prepared_output = _source(root, "prepare", task_id)
            assert (await client.post(URL, json=prepared)).status_code == 202
            prepared_result = await _done(registry, prepared)
            assert prepared_result["status"] == "succeeded", prepared_result
            assert not (prepare_input / "package-lock.json").exists()
            assert {path.name for path in prepared_output.iterdir()} == {"package-lock.json"}
            lock = (prepared_output / "package-lock.json").read_bytes()
            assert json.loads(lock)["packages"]["node_modules/fixture"]["resolved"].startswith("https://registry.npmjs.org/")

            prepared["phase"] = "build"
            assert (await client.post(URL, json=prepared)).status_code == 409
            foreign_lock = lock.replace(b"https://registry.npmjs.org/", b"https://foreign.test/")
            rejected, _, rejected_output = _source(root, "build", task_id, lock=foreign_lock)
            assert (await client.post(URL, json=rejected)).status_code == 202
            assert (await _done(registry, rejected))["errorCode"] == "NPM_SOURCE_NOT_ALLOWED"
            assert not list(rejected_output.iterdir())

            cancelled, _, cancelled_output = _source(
                root, "build", task_id, lock=lock,
                build_script="console.log('synthetic-cancel-started'); setInterval(() => {}, 1000);",
            )
            ordinary, committed, output = _source(root, "build", task_id, lock=lock)
            assert (await client.post(URL, json=cancelled)).status_code == 202
            await asyncio.wait_for(build_entered.wait(), 35)
            assert (await client.post(URL, json=ordinary)).status_code == 202
            cancel_path = f"{URL}/{cancelled['buildId']}/cancel"
            assert (await client.post(cancel_path)).json() == {"status": "pending"}
            assert (await _done(registry, cancelled))["status"] == "cancelled"
            assert (await client.post(cancel_path)).json() == {"status": "stopped"}
            assert not list(cancelled_output.iterdir())
            assert await npm_builder._labeled_containers(npm_builder.BUILD_LABEL, UUID(cancelled["buildId"])) == []

            ordinary_result = await _done(registry, ordinary)
            assert ordinary_result["status"] == "succeeded", ordinary_result
            assert (output / "index.html").read_text(encoding="utf-8") == "<p>build passed</p>"
            assert (committed / "package-lock.json").read_bytes() == lock
            assert not (committed / "node_modules").exists()
            assert callbacks[ordinary["buildId"]]["environment"] == {"nodeImage": npm_builder.NODE_IMAGE}
            assert callbacks[ordinary["buildId"]]["inputHash"] == ordinary["inputHash"]
            assert callbacks[ordinary["buildId"]]["commitId"] == ordinary["commitId"]
            for step, command, network, build_id in calls:
                assert build_id != UUID(rejected["buildId"])
                if step in {"prepare", "install"}:
                    assert network == settings.paimeng_npm_build_network and "--ignore-scripts" in command
                    assert command[1] == ("install" if step == "prepare" else "ci")
                else:
                    assert network is None
        finally:
            await registry.close()

    # 可信探针验证同一内部网络可通过代理访问 registry，但不能直连实际 registry。
    resolved = await fixed_npm.NpmProxy.discover(settings)
    probe = tmp_path / "probe"
    probe.mkdir()
    program = """
const assert = require('node:assert/strict');
const args = process.argv.slice(1);
(async () => {
  const proxy = await fetch(args[0] + '/fixture', {signal: AbortSignal.timeout(2000)});
  assert.equal(proxy.status, 200);
  assert.equal((await proxy.json()).name, 'fixture');
  await assert.rejects(fetch('http://' + args[1] + '/fixture', {signal: AbortSignal.timeout(1000)}));
})().catch(error => {console.error(error); process.exitCode = 1});
"""
    outcome = await npm_builder._run_container(
        probe, "probe", ["node", "-e", program, resolved.origin, proxy], 20, build_id=uuid4(),
        proxy_network=resolved.network, proxy_host=resolved.host_entry,
    )
    assert outcome.success, outcome.log

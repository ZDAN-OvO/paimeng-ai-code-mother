import asyncio
import json
from time import monotonic
from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
import pytest

from app.agent import run_registry
from app.agent.execution_authorizer import ExecutionAuthorizer
from app.agent.responses import FunctionCall
from app.agent.runner import GenerationRunner
from app.api.dependencies import get_history
from app.builder import npm_builder
from app.builder.npm_builder import BuildResult
from app.db.history_repository import HistorySnapshot
from app.main import create_app
from app.tools.external_tools import ExternalTools

RUN = "/internal/v1/generation/runs"
HEADERS = {"X-Internal-Token": "test_internal_token"}


class Model:
    token_count = staticmethod(len)

    def __init__(self):
        self.started = asyncio.Event()
        self.stopped = asyncio.Event()
        self.calls = 0

    async def stream(self, turn, _items, _schemas):
        self.calls += 1
        if self.calls == 1:
            turn.calls[0] = FunctionCall("exit", "exit", "{}")
            yield turn.visible.push("开始检查。", final=True)
            return
        self.started.set()
        try:
            await asyncio.Future()
        finally:
            self.stopped.set()


@pytest.fixture
def cancellation(settings, tmp_path, make_message, monkeypatch):
    task_id = uuid4()
    staging = tmp_path / "code_staging" / "vue_project_123" / str(task_id)
    staging.mkdir(parents=True)
    staged_file = staging / "package.json"
    staged_file.write_text("{}", encoding="utf-8")
    body = {
        "appId": "123", "userId": "456", "taskId": str(task_id), "codeGenType": "vue_project",
        "message": "生成网页", "executionToken": "fixture-execution",
    }
    history = AsyncMock()
    message = make_message(20)
    history.start_generation.return_value = message
    history.load_context.return_value = HistorySnapshot(1, [message])
    model = Model()
    model_request = []

    def authorize(request):
        assert request.url.path == f"/api/internal/v1/apps/123/tasks/{task_id}/authorize-execution"
        assert request.method == "POST"
        assert request.headers["X-Internal-Token"] == HEADERS["X-Internal-Token"]
        assert json.loads(request.content) == {"executionToken": body["executionToken"]}
        history.start_generation.assert_not_called()
        model_request.append(request)
        return httpx.Response(204)

    app = create_app(settings)
    app.state.settings = settings
    app.state.runs = run_registry.RunRegistry()
    app.state.execution_authorizer = ExecutionAuthorizer(settings, transport=httpx.MockTransport(authorize))
    app.state.generation = GenerationRunner(
        model, tmp_path, 10_000, ExternalTools(settings), max_tool_calls=settings.max_tool_calls,
    )
    app.dependency_overrides[get_history] = lambda: history
    cleanup = AsyncMock(return_value=True)
    monkeypatch.setattr(run_registry, "stop_task_containers", cleanup)
    build = AsyncMock(return_value=BuildResult(False, "build", "修正测试项目"))
    monkeypatch.setattr("app.agent.runner.NpmBuilder.build", build)
    return app, body, model, history, cleanup, staged_file, model_request, build


def api(app):
    return httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test", headers=HEADERS)


def frames(response):
    assert response.status_code == 200, response.text
    return [
        (name.removeprefix("event: "), json.loads(payload.removeprefix("data: ")))
        for name, payload in (frame.splitlines() for frame in response.text.strip().split("\n\n"))
    ]


async def test_cancelling_started_stream_stops_model_and_preserves_completed_build(cancellation):
    app, body, model, history, cleanup, staged, requests, _ = cancellation
    task_id = body["taskId"]
    cleaning = asyncio.Event()
    allow_cleanup = asyncio.Event()

    async def clean(_task_id):
        cleaning.set()
        await allow_cleanup.wait()
        return True

    cleanup.side_effect = clean
    async with api(app) as client, asyncio.TaskGroup() as group:
        response = group.create_task(client.post(RUN, json=body))
        await asyncio.wait_for(model.started.wait(), 2)
        assert (await client.post(RUN, json=body)).status_code == 409
        started = monotonic()
        assert (await client.post(f"{RUN}/{task_id}/cancel")).json() == {"status": "pending"}
        await asyncio.wait_for(model.stopped.wait(), 1)
        assert monotonic() - started < 1
        await asyncio.wait_for(cleaning.wait(), 2)
        assert (await client.post(f"{RUN}/{task_id}/cancel")).json() == {"status": "pending"}
        assert not response.done()
        allow_cleanup.set()
        events = frames(await asyncio.wait_for(response, 2))
        assert (await client.post(f"{RUN}/{task_id}/cancel")).json() == {"status": "stopped"}
    kind, terminal = events[-1]
    assert kind == "cancelled" and terminal["content"] == "已停止生成"
    process = terminal["processRecord"]
    assert process["outcome"] == "cancelled" and process["durationMs"] >= 0
    assert [item["id"] for item in process["items"]] == ["reply-1", "tc-1", "bld-1"]
    built = [frame["buildResult"] for name, frame in events if name == "build_status" and "buildResult" in frame]
    assert built == [terminal["buildResult"]] == [
        {"attempt": 1, "success": False, "step": "build", "log": "修正测试项目"},
    ]
    assert staged.exists() and len(requests) == 1
    assert app.state.runs.active == {}
    history.start_generation.assert_awaited_once()
    history.commit_generation_result.assert_not_called()


async def test_early_stop_then_expiry_or_restart_still_checks_java(cancellation, monkeypatch):
    app, body, model, history, cleanup, staged, requests, build = cancellation
    task_id = body["taskId"]
    now = 10.0
    monkeypatch.setattr(run_registry, "monotonic", lambda: now)
    rejected = []

    def reject(request):
        rejected.append(request.url.path)
        return httpx.Response(403)

    app.state.execution_authorizer.transport = httpx.MockTransport(reject)
    async with api(app) as client:
        assert (await client.post(f"{RUN}/{task_id}/cancel", headers={"X-Internal-Token": "wrong"})).status_code == 401
        cleanup.assert_not_called()
        assert (await client.post(f"{RUN}/{task_id}/cancel")).json() == {"status": "stopped"}
        assert (await client.post(RUN, json=body)).status_code == 409
        assert rejected == []
        now += app.state.runs.ttl + 1
        assert (await client.post(RUN, json=body)).status_code == 409
        app.state.runs = run_registry.RunRegistry()
        assert (await client.post(RUN, json=body)).status_code == 409
    assert rejected == [f"/api/internal/v1/apps/123/tasks/{task_id}/authorize-execution"] * 2
    history.start_generation.assert_not_called()
    build.assert_not_called()
    assert not model.started.is_set() and not requests and staged.exists()


@pytest.mark.parametrize(("upstream", "status"), [(200, 503), (503, 503), (401, 409), (None, 422)])
async def test_missing_or_invalid_authorization_never_starts_plain_text(cancellation, upstream, status):
    app, body, model, history, cleanup, staged, _, build = cancellation
    authorize = AsyncMock(return_value=httpx.Response(upstream or 204))
    app.state.execution_authorizer.transport = httpx.MockTransport(authorize)
    body["codeGenType"] = "html"
    if upstream is None:
        del body["executionToken"]
    async with api(app) as client:
        response = await client.post(RUN, json=body)
    assert response.status_code == status and "fixture-execution" not in response.text
    assert authorize.await_count == (0 if upstream is None else 1)
    history.start_generation.assert_not_called()
    cleanup.assert_not_called()
    build.assert_not_called()
    assert app.state.runs.active == {} and model.calls == 0 and staged.exists()


async def test_stop_while_waiting_for_java_authorization(cancellation):
    app, body, model, history, cleanup, _, _, build = cancellation
    entered = asyncio.Event()
    exited = asyncio.Event()

    async def wait_for_java(_request):
        entered.set()
        try:
            await asyncio.Future()
        finally:
            exited.set()

    app.state.execution_authorizer.transport = httpx.MockTransport(wait_for_java)
    async with api(app) as client, asyncio.TaskGroup() as group:
        response = group.create_task(client.post(RUN, json=body))
        await asyncio.wait_for(entered.wait(), 2)
        assert (await client.post(f"{RUN}/{body['taskId']}/cancel")).json() == {"status": "pending"}
        await asyncio.wait_for(exited.wait(), 1)
        assert (await asyncio.wait_for(response, 2)).status_code == 409
    cleanup.assert_awaited_once()
    history.start_generation.assert_not_called()
    build.assert_not_called()
    assert model.calls == 0 and app.state.runs.active == {}


async def test_cancel_during_docker_create_removes_container_after_creation(tmp_path, monkeypatch):
    creating = asyncio.Event()
    created = asyncio.Event()
    commands = []
    create_finished = False

    async def docker(arguments, _log):
        nonlocal create_finished
        commands.append(arguments)
        if arguments[0] == "create":
            creating.set()
            await created.wait()
            create_finished = True
        if arguments[0] == "rm":
            assert create_finished
        return 0

    monkeypatch.setattr(npm_builder, "_docker", docker)
    task_id = uuid4()
    running = asyncio.create_task(npm_builder._run_container(
        tmp_path, "build", ["npm", "run", "build"], 3, task_id=task_id,
    ))
    try:
        await asyncio.wait_for(creating.wait(), 1)
        running.cancel()
        created.set()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(running, 1)
    finally:
        if not running.done():
            running.cancel()
            await asyncio.gather(running, return_exceptions=True)
    create, remove = commands
    assert f"--label=paimeng.task_id={task_id}" in create
    assert remove == ["rm", "--force", create[2]]


@pytest.mark.parametrize("terminal", [None, "completed", "failed"])
async def test_asgi_disconnect_only_stops_before_terminal(cancellation, terminal):
    app, body, model, _, cleanup, _, _, _ = cancellation
    if terminal is not None:
        body["codeGenType"] = "html"
        staging = app.state.generation.workspace_root / "code_staging" / "html_123" / body["taskId"]
        if terminal == "completed":
            staging.mkdir(parents=True)
            (staging / "index.html").write_text("<p>fixture</p>", encoding="utf-8")

            async def summarize(turn, _items, _schemas):
                yield turn.visible.push("保留现有页面。", final=True)

            app.state.generation.model.stream = summarize

    disconnected = asyncio.Event()
    body_read = False
    messages = []

    async def receive():
        nonlocal body_read
        if not body_read:
            body_read = True
            return {"type": "http.request", "body": json.dumps(body).encode(), "more_body": False}
        if terminal is None:
            await model.started.wait()
        else:
            await disconnected.wait()
        return {"type": "http.disconnect"}

    async def send(message):
        messages.append(message)
        if terminal and message.get("body", b"").startswith(f"event: {terminal}\n".encode()):
            disconnected.set()
            await asyncio.Future()

    await asyncio.wait_for(app({
        "type": "http", "asgi": {"version": "3.0", "spec_version": "2.4"}, "http_version": "1.1",
        "method": "POST", "scheme": "http", "path": RUN, "query_string": b"",
        "headers": [(b"content-type", b"application/json"), (b"x-internal-token", b"test_internal_token")],
    }, receive, send), 2)
    assert messages[0]["status"] == 200 and app.state.runs.active == {}
    if terminal is None:
        assert model.stopped.is_set()
        cleanup.assert_awaited_once()
    else:
        assert disconnected.is_set()
        cleanup.assert_not_awaited()


@pytest.mark.parametrize("operation", ["readFile", "exit", "build"])
async def test_cancel_running_steps_retains_only_audited_tool_arguments(cancellation, monkeypatch, operation):
    app, body, _, _, _, _, _, build = cancellation
    entered = asyncio.Event()
    stopped = asyncio.Event()

    async def block(*_args, **_kwargs):
        entered.set()
        try:
            await asyncio.Future()
        finally:
            stopped.set()

    if operation == "build":
        build.side_effect = block
    else:
        from app.tools.dispatcher import ToolDispatcher

        model = app.state.generation.model
        original_stream = model.stream

        async def stream(turn, items, schemas):
            async for text in original_stream(turn, items, schemas):
                yield text
            if operation == "readFile":
                turn.calls[0] = FunctionCall("read", "readFile", '{"relativeFilePath":"package.json"}')

        model.stream = stream
        monkeypatch.setattr(ToolDispatcher, "call", block)

    async with api(app) as client, asyncio.TaskGroup() as group:
        response = group.create_task(client.post(RUN, json=body))
        await asyncio.wait_for(entered.wait(), 2)
        assert (await client.post(f"{RUN}/{body['taskId']}/cancel")).json() == {"status": "pending"}
        await asyncio.wait_for(stopped.wait(), 2)
        events = frames(await asyncio.wait_for(response, 2))
    assert events[-1][0] == "cancelled"
    step = events[-1][1]["processRecord"]["items"][-1]
    assert step["status"] == "cancelled" and step["summary"] == "已停止"
    running = next(frame for kind, frame in events if frame.get("itemId") == step["id"])
    assert running["hasDetail"] is (operation != "exit")
    assert step["hasDetail"] is (operation == "readFile")
    if operation == "readFile":
        assert step["detail"] == running["detail"]
        assert json.loads(step["detail"]["arguments"]) == {"relativeFilePath": "package.json"}
        assert step["detail"]["output"] is None
    else:
        assert step["detail"] is None


async def test_cancel_after_external_tool_start_keeps_only_validated_arguments(cancellation, make_message):
    app, body, model, history, _, _, _, _ = cancellation
    started = asyncio.Event()
    outbound_started = asyncio.Event()
    body_read = False
    outbound_queries = []
    sent = []

    async def transport(request):
        outbound_queries.append(request.url.params["q"])
        outbound_started.set()
        await asyncio.Future()

    settings = app.state.settings.model_copy(update={"searxng_base_url": "http://search.test"})
    app.state.generation.external_tools = ExternalTools(settings, transport=httpx.MockTransport(transport))

    async def stream(turn, _items, _schemas):
        turn.calls[0] = FunctionCall("reject", "searchWeb", '{"query":"password=synthetic_blocked","maxResults":false}')
        turn.calls[1] = FunctionCall("active", "searchWeb", '{"query":"Bearer synthetic_overwritten","query":"咖啡"}')
        yield ""

    model.stream = stream

    async def receive():
        nonlocal body_read
        if not body_read:
            body_read = True
            return {"type": "http.request", "body": json.dumps(body).encode(), "more_body": False}
        await asyncio.Future()

    async def send(message):
        sent.append(message)
        chunk = message.get("body", b"")
        if chunk.startswith(b"event: tool_start\n") and b'"toolCallId":"active"' in chunk:
            started.set()

    async with api(app) as client, asyncio.TaskGroup() as group:
        response = group.create_task(app({
            "type": "http", "asgi": {"version": "3.0", "spec_version": "2.4"}, "http_version": "1.1",
            "method": "POST", "scheme": "http", "path": RUN, "query_string": b"",
            "headers": [(b"content-type", b"application/json"), (b"x-internal-token", b"test_internal_token")],
        }, receive, send))
        await asyncio.wait_for(started.wait(), 2)
        await asyncio.wait_for(outbound_started.wait(), 2)
        assert (await client.post(f"{RUN}/{body['taskId']}/cancel")).json() == {"status": "pending"}
        await asyncio.wait_for(response, 2)

        raw = b"".join(message.get("body", b"") for message in sent)
        assert b"synthetic_" not in raw
        events = frames(httpx.Response(sent[0]["status"], content=raw))
        starts = {frame["toolCallId"]: frame for kind, frame in events if kind == "tool_start"}
        assert starts["reject"]["target"] == "" and starts["reject"]["detail"]["arguments"] == "{}"
        assert starts["active"]["target"] == "咖啡"
        assert starts["active"]["detail"]["arguments"] == '{"query":"咖啡"}'
        assert events[-1][0] == "cancelled"
        record = events[-1][1]["processRecord"]
        rejected, active = record["items"]
        assert rejected["status"] == "failed" and rejected["detail"]["arguments"] == "{}"
        assert active["status"] == "cancelled" and active["detail"] == starts["active"]["detail"]
        assert outbound_queries == ["咖啡"]

        history.commit_generation_result.return_value = make_message(45, "ai")
        commit = await client.post("/internal/v1/apps/123/messages/commit-result", json={
            "taskId": body["taskId"], "status": "cancelled", "content": "已停止生成", "processRecord": record,
            "buildResult": events[-1][1]["buildResult"],
        })
        assert commit.status_code == 200, commit.text
        assert history.commit_generation_result.await_args.args[-1] == record


async def test_direct_writer_blocks_second_task_until_git_subprocess_exits(cancellation, monkeypatch):
    from app.agent.workspace_callbacks import WorkspaceCallbacks
    from app.tools.local_git import LocalGit

    app, body, _, _, cleanup, _, _, _ = cancellation
    body["workspaceMode"] = "direct"
    workspace = app.state.generation.workspace_root / "code_output" / "vue_project_123"
    workspace.mkdir(parents=True)
    app.state.generation.workspace_callbacks = WorkspaceCallbacks(app.state.settings)
    repo = LocalGit(workspace, vue=True)
    await repo.init()
    real_spawn = asyncio.create_subprocess_exec
    started = asyncio.Event()
    draining = asyncio.Event()
    release = asyncio.Event()
    commands = []

    class DelayedExit:
        returncode = None

        async def communicate(self, _data=None):
            started.set()
            await release.wait()
            self.returncode = -9
            return b"", b""

        def kill(self):
            draining.set()

    async def spawn(program, *args, **kwargs):
        if "rev-parse" in args:
            commands.append(args)
            return DelayedExit()
        return await real_spawn(program, *args, **kwargs)

    monkeypatch.setattr(asyncio, "create_subprocess_exec", spawn)
    async with api(app) as client, asyncio.TaskGroup() as group:
        run = group.create_task(client.post(RUN, json=body))
        await asyncio.wait_for(started.wait(), 6)
        task = body["taskId"]
        assert (await client.post(f"{RUN}/{task}/cancel")).json() == {"status": "pending"}
        await asyncio.wait_for(draining.wait(), 2)
        cleanup.assert_not_called()
        assert (await client.post(RUN, json={**body, "taskId": str(uuid4())})).status_code == 409
        assert (await client.post(f"{RUN}/{task}/cancel")).json() == {"status": "pending"}
        release.set()
        assert frames(await asyncio.wait_for(run, 3))[-1][0] == "cancelled"
        assert (await client.post(f"{RUN}/{task}/cancel")).json() == {"status": "stopped"}

    assert len(commands) == 1
    assert app.state.runs.app_writers == set()

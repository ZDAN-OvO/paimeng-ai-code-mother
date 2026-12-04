import json
import logging
from functools import partial
from unittest.mock import AsyncMock
from urllib.parse import quote
from uuid import UUID, uuid4

import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_openai import ChatOpenAI

from app.api.dependencies import get_history
from app.builder.npm_builder import BuildResult, _CommandLog
from app.db.history_repository import GenerationTaskNotFound, HistorySnapshot, MessageConflict, SummaryHistory
from app.db.models import ImageAttachment
from app.main import create_app
from app.tools.sensitive_urls import REDACTED
from app.tools.workspace_tools import ToolResult

HEADERS = {"X-Internal-Token": "test_internal_token"}
RUN_URL = "/internal/v1/generation/runs"
COMMIT_URL = "/internal/v1/apps/123/messages/commit-result"
ATTACHMENT = {
    "id": "9223372036854775807", "url": "/api/app/chat/images/9223372036854775807/content",
    "mimeType": "image/png", "sizeBytes": 68, "width": 1, "height": 1,
}


def _text(text, index=0):
    return {
        "type": "response.output_text.delta", "item_id": "msg_1", "output_index": index,
        "content_index": 0, "delta": text,
    }


def _finish(status="completed", output=()):
    return {
        "type": f"response.{status}",
        "response": {
            "id": "resp_1", "object": "response", "created_at": 0, "model": "test-model",
            "status": status, "output": list(output),
        },
    }


def _call(index, call_id, name, arguments, *, suffix_on_done=False):
    item_id = f"fc_{call_id}"
    args = json.dumps(arguments, ensure_ascii=False)
    split = len(args) // 2
    events = [{
        "type": "response.output_item.added", "output_index": index,
        "item": {"type": "function_call", "id": item_id, "call_id": call_id, "name": name, "arguments": ""},
    }, {
        "type": "response.function_call_arguments.delta", "output_index": index,
        "item_id": item_id, "delta": args[:split],
    }]
    if not suffix_on_done:
        events.append({
            "type": "response.function_call_arguments.delta", "output_index": index,
            "item_id": item_id, "delta": args[split:],
        })
    return [*events, {
        "type": "response.function_call_arguments.done", "output_index": index,
        "item_id": item_id, "name": name, "arguments": args,
    }]


def _events(response):
    assert response.status_code == 200, response.text
    assert response.headers["content-type"].startswith("text/event-stream")
    events = []
    for frame in response.text.strip().split("\n\n"):
        kind, payload = frame.splitlines()
        events.append((kind.removeprefix("event: "), json.loads(payload.removeprefix("data: "))))
    return events


@pytest.fixture
def generation(settings, tmp_path, monkeypatch, make_message, request):
    if hasattr(request, "param"):
        settings.max_tool_calls = request.param
    current = make_message(34)
    history = AsyncMock()
    requests = []
    turns = []

    def respond(request):
        assert request.url.path == "/v1/responses"
        body = json.loads(request.content)
        assert body["stream"] is True and body["store"] is False
        assert {"max_input_tokens", "max_output_tokens", "max_tokens", "max_completion_tokens"}.isdisjoint(body)
        requests.append(body)
        events = turns.pop(0)
        if isinstance(events, httpx.Response):
            return events
        lines = (
            f"data: {json.dumps(dict(event, sequence_number=index))}\n\n"
            for index, event in enumerate(events)
        )
        return httpx.Response(200, headers={"content-type": "text/event-stream"}, text="".join(lines))

    gateway = httpx.AsyncClient(transport=httpx.MockTransport(respond))
    monkeypatch.setattr("app.model.ChatOpenAI", partial(ChatOpenAI, http_async_client=gateway))
    monkeypatch.setattr(ChatOpenAI, "get_num_tokens", lambda _model, text: len(text))
    settings.paimeng_workspace_root = tmp_path
    settings.searxng_base_url = None
    app = create_app(settings)
    app.dependency_overrides[get_history] = lambda: history

    with TestClient(app) as client:
        client.app.state.execution_authorizer.transport = httpx.MockTransport(lambda _: httpx.Response(204))

        def start(mode="html", message="生成一个网站"):
            task = uuid4()
            workspace = tmp_path / "code_staging" / f"{mode}_123" / str(task)
            workspace.mkdir(parents=True)
            current_message = current.model_copy(update={"message": message})
            history.start_generation.return_value = current_message
            history.load_context.return_value = HistorySnapshot(1, [current_message])
            request = {
                "appId": "123", "userId": "456", "taskId": str(task), "codeGenType": mode, "message": message,
                "executionToken": "fixture-execution",
            }
            return workspace, request

        yield client, history, turns, requests, start


@pytest.mark.parametrize("mode", ["html", "multi_file", "vue_project"])
def test_generation_leaves_token_limits_to_gateway(generation, monkeypatch, mode):
    client, _, turns, requests, start = generation
    workspace, request = start(mode)
    content = "<html><body>" + "页面内容" * 2_000 + "</body></html>"
    summary = "页面已完成。" * 1_000
    monkeypatch.setattr("app.agent.runner.NpmBuilder.build", AsyncMock(return_value=BuildResult(True, "build")))
    turns.extend([
        [*_call(0, "write", "writeFile", {"relativeFilePath": "index.html", "content": content}),
         *_call(1, "exit", "exit", {}), _finish()],
        [_text(summary), _finish()],
    ])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "completed"
    assert events[-1][1]["content"] == summary
    assert (workspace / "index.html").read_text(encoding="utf-8") == content
    assert len(requests) == 2


@pytest.mark.parametrize("mode", ["html", "multi_file", "vue_project"])
def test_image_signing_rotates_and_only_public_image_reaches_files(
    generation, make_message, monkeypatch, caplog, mode,
):
    client, history, turns, requests, start = generation
    workspace, request = start(mode)
    image_id = ATTACHMENT["id"]
    request.update(attachments=[ATTACHMENT], executionToken="fixture-execution")
    past = make_message(33).model_copy(update={
        "attachments": [ImageAttachment.model_validate({
            **ATTACHMENT, "id": "12", "url": "/api/app/chat/images/12/content",
        })],
    })
    history.load_context.return_value = HistorySnapshot(2, [past, history.start_generation.return_value])
    signed = [
        f"https://private-gateway.example/object?test_signature=mock-private-value-{index}"
        for index in range(3)
    ]
    public = "https://cdn.example/public-assets/photo.png"
    callbacks = []
    sign_count = 0

    def java(callback):
        nonlocal sign_count
        assert callback.headers["X-Internal-Token"] == HEADERS["X-Internal-Token"]
        root = f"/api/internal/v1/apps/123/tasks/{request['taskId']}/image-attachments/"
        assert callback.url.path.startswith(root)
        action = callback.url.path.removeprefix(root)
        callbacks.append(action)
        body = json.loads(callback.content)
        assert body.pop("executionToken") == "fixture-execution"
        if action == "sign":
            assert body == {"imageIds": [image_id]}
            # 每次新请求才拿到不同地址，用后失效。
            assert len(requests) == sign_count
            url = signed[sign_count]
            sign_count += 1
            return httpx.Response(200, json={"images": [{"id": image_id, "inputImageUrl": url}]})
        assert action == "12/reserve-public" and body == {}
        return httpx.Response(200, json={"publicUrl": public})

    client.app.state.generation.image_client.transport = httpx.MockTransport(java)
    external = AsyncMock(side_effect=AssertionError("敏感地址不可交给外部工具"))
    monkeypatch.setattr("app.tools.external_tools.ExternalTools.call", external)
    html = f'<img src="{public}" alt="用户图片">'
    build = AsyncMock(return_value=BuildResult(True, "build"))
    monkeypatch.setattr("app.agent.runner.NpmBuilder.build", build)
    escaped = signed[0].replace("/", r"\u002f")
    nested_percent = quote(quote(signed[0], safe=""), safe="")
    turns.extend([
        [
            _text("我先准备图片。"), _text(signed[0][:20]), _text(signed[0][20:]),
            *_call(1, "search", "searchWeb", {"query": escaped}),
            *_call(2, "fetch", "fetchWebPage", {"url": nested_percent}),
            *_call(3, "private", "writeFile", {"relativeFilePath": "index.html", "content": escaped}),
            *_call(4, "reserve", "publishImage", {"imageId": "12"}), _finish(),
        ],
        [
            *_call(0, "public", "writeFile", {"relativeFilePath": "index.html", "content": html}),
            *_call(1, "exit", "exit", {}), _finish(),
        ],
        [
            _text("<think>检查</think>已更新。"),
            _text(signed[2][:5]), _text(signed[2][5:38]), _text(signed[2][38:]),
            _text(" 已交付。"), _finish(),
        ],
    ])

    caplog.set_level(logging.DEBUG)
    response = client.post(RUN_URL, json=request, headers=HEADERS)
    events = _events(response)
    assert events[-1][0] == "completed"
    assert events[-1][1]["content"] == f"已更新。{REDACTED} 已交付。"
    assert "".join(data["text"] for event, data in events if event == "delta") == events[-1][1]["content"]
    assert REDACTED in events[0][1]["text"]
    assert [
        data["toolCallId"] for event, data in events if event == "tool_result" and data["isError"]
    ] == ["search", "fetch", "private"]
    assert (workspace / "index.html").read_text(encoding="utf-8") == html
    assert callbacks == ["sign", "12/reserve-public", "sign", "sign"]
    for index, payload in enumerate(requests):
        user_messages = [item["content"] for item in payload["input"] if item.get("role") == "user"]
        assert isinstance(user_messages[0], str) and "/api/app/chat/images/12/content" in user_messages[0]
        blocks = user_messages[1]
        assert blocks[0]["type"] == "input_text" and image_id in blocks[0]["text"]
        assert blocks[1:] == [{"type": "input_image", "image_url": signed[index], "detail": "auto"}]
        for prior in signed[:index]:
            assert prior not in json.dumps(payload)
    assert "publishImage" in {tool["name"] for tool in requests[0]["tools"]}
    assert all(
        item["arguments"] == "{}" for item in requests[1]["input"] if item.get("call_id") in {"search", "fetch", "private"}
        and item.get("type") == "function_call"
    )
    assert "mock-private-value" not in response.text and "private-gateway.example" not in response.text
    assert "mock-private-value" not in caplog.text and "fixture-execution" not in caplog.text
    assert history.start_generation.await_args.kwargs["attachments"] == [ImageAttachment.model_validate(ATTACHMENT)]
    assert "executionToken" not in history.start_generation.await_args.kwargs
    external.assert_not_awaited()


def test_gateway_image_error_returns_safe_chinese_diagnostics(generation, caplog):
    client, _, turns, _, start = generation
    _, request = start()
    request.update(attachments=[ATTACHMENT], executionToken="fixture-execution")
    signed = "https://private.example/image?test_signature=mock-private-value"
    client.app.state.generation.image_client.transport = httpx.MockTransport(
        lambda _: httpx.Response(200, json={"images": [{"id": ATTACHMENT["id"], "inputImageUrl": signed}]}),
    )
    turns.append(httpx.Response(400, json={"error": {"message": f"Unable to download image {signed}"}}))
    caplog.set_level(logging.DEBUG)
    response = client.post(RUN_URL, json=request, headers=HEADERS)
    [(kind, error)] = _events(response)
    assert kind == "failed" and error["code"] == "MODEL_ERROR"
    assert "模型网关无法读取图片地址" in error["message"]
    assert signed not in response.text and signed not in caplog.text


@pytest.mark.parametrize("generation", [2], indirect=True)
def test_tool_call_limit_is_configurable(generation):
    client, _, turns, requests, start = generation
    _, request = start()
    turns.append([
        *_call(0, "w1", "writeFile", {"relativeFilePath": "index.html", "content": "a"}),
        *_call(1, "w2", "writeFile", {"relativeFilePath": "about.html", "content": "b"}),
        _finish(),
    ])
    turns.append([
        *_call(0, "w3", "writeFile", {"relativeFilePath": "c.html", "content": "c"}),
        _finish(),
    ])
    response = client.post(RUN_URL, json=request, headers=HEADERS)
    events = _events(response)
    assert len(requests) == 2
    assert events[-1][0] == "failed"
    assert events[-1][1]["code"] == "TOOL_LIMIT"


def test_text_follow_up_can_reserve_history_image_without_signing(generation, make_message):
    client, history, turns, requests, start = generation
    workspace, request = start(message="也把上一轮的图片放在首页")
    request["executionToken"] = "fixture-execution"
    previous = make_message(33).model_copy(update={"attachments": [ImageAttachment.model_validate(ATTACHMENT)]})
    history.load_context.return_value = HistorySnapshot(2, [previous, history.start_generation.return_value])
    public = "https://cdn.example/public-assets/photo.png"
    callbacks = []

    def java(callback):
        callbacks.append(callback.url.path)
        assert callback.url.path.endswith(f"/{ATTACHMENT['id']}/reserve-public")
        return httpx.Response(200, json={"publicUrl": public})

    client.app.state.generation.image_client.transport = httpx.MockTransport(java)
    turns.extend([
        [*_call(0, "reserve", "publishImage", {"imageId": ATTACHMENT["id"]}), _finish()],
        [*_call(0, "write", "writeFile", {
            "relativeFilePath": "index.html", "content": f'<img src="{public}">',
        }), _finish()],
        [_text("已添加图片。"), _finish()],
    ])
    assert _events(client.post(RUN_URL, json=request, headers=HEADERS))[-1][0] == "completed"
    assert len(callbacks) == 1
    assert all("input_image" not in json.dumps(payload) for payload in requests)
    assert ATTACHMENT["url"] in requests[0]["input"][1]["content"]
    assert public in (workspace / "index.html").read_text(encoding="utf-8")


def test_signed_url_in_built_candidate_refuses_delivery(generation, monkeypatch):
    client, _, turns, _, start = generation
    workspace, request = start("vue_project")
    request.update(attachments=[ATTACHMENT], executionToken="fixture-execution")
    signed = "https://private.example/image?test_signature=mock-private-value"
    client.app.state.generation.image_client.transport = httpx.MockTransport(
        lambda _: httpx.Response(200, json={"images": [{"id": ATTACHMENT["id"], "inputImageUrl": signed}]}),
    )
    turns.append([*_call(0, "exit", "exit", {}), _finish()])

    async def build(_builder, _workspace):
        (workspace / "dist").mkdir()
        (workspace / "dist" / "index.html").write_text(f'<img src="{signed}">', encoding="utf-8")
        return BuildResult(True, "build")

    monkeypatch.setattr("app.agent.runner.NpmBuilder.build", build)
    response = client.post(RUN_URL, json=request, headers=HEADERS)
    kind, error = _events(response)[-1]
    assert kind == "failed" and error["code"] == "BUILD_FAILED"
    assert error["buildResult"]["step"] == "workspace" and "私有图片地址" in error["buildResult"]["log"]
    assert signed not in response.text


@pytest.mark.parametrize("mode", ["html", "multi_file"])
def test_static_generation_separates_process_from_final_summary(generation, mode, monkeypatch):
    client, history, turns, requests, start = generation
    workspace, request = start(mode)
    html = "<!doctype html><html><body>站点</body></html>"
    build = AsyncMock(side_effect=AssertionError("静态页面不能启动 Docker"))
    monkeypatch.setattr("app.agent.runner.NpmBuilder.build", build)
    turns.extend([
        [
            _text("网关漏了起始标签</th"), _text("ink>\n<thi"), _text("nk>比较方案</think>"),
            _text("先查阅资料。"),
            *_call(1, "search", "searchWeb", {"query": "咖啡馆"}), _finish(),
        ],
        [
            *_call(0, "write", "writeFile", {"relativeFilePath": "index.html", "content": html}),
            *_call(1, "exit", "exit", {}), _finish(),
        ],
        [_text("<think>检查页面</think>完成"), _text("页面。"), _finish()],
    ])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    tools = {tool["name"] for tool in requests[0]["tools"]}
    assert {"writeFile", "readFile", "modifyFile", "exit", "searchWeb", "fetchWebPage", "searchImages", "publishImage"} <= tools
    if mode == "html":
        assert len(tools) == 8
    assert "tools" not in requests[2]
    completed = events[-1][1]
    assert events[-1][0] == "completed" and completed["buildResult"] is None
    assert completed["content"] == "完成页面。"
    assert [body["text"] for kind, body in events if kind == "delta"] == ["完成", "页面。"]
    record = completed["processRecord"]
    assert record["version"] == 1 and record["outcome"] == "success"
    assert record["durationMs"] >= 0 and record["startedAt"] <= record["finishedAt"]
    assert [item["id"] for item in record["items"]] == ["reply-1", "tc-search", "tc-write", "tc-exit"]
    assert record["items"][0] == {"id": "reply-1", "kind": "reply", "text": "\n先查阅资料。"}
    assert events[0] == ("process_reply", {"itemId": "reply-1", "text": "\n先查阅资料。"})
    search_start, search_result = events[1:3]
    assert search_start[0] == "tool_start" and search_result[0] == "tool_result"
    assert search_start[1]["itemId"] == search_result[1]["itemId"] == "tc-search"
    assert search_result[1]["isError"] and record["items"][1]["status"] == "failed"
    assert search_result[1]["target"] == "咖啡馆" and "未配置" in search_result[1]["summary"]
    assert (workspace / "index.html").read_text(encoding="utf-8") == html
    assert [item["content"] for item in requests[0]["input"] if item["role"] == "user"] == [request["message"]]
    build.assert_not_awaited()
    history.commit_generation_result.assert_not_called()


@pytest.mark.parametrize("memory_mode", ["enabled", "read-only"])
def test_enhanced_chat_reads_memory_and_reports_writes_through_internal_events(generation, monkeypatch, memory_mode):
    client, history, turns, requests, start = generation
    phrase = "以后请默认用深蓝色"
    workspace, request = start("vue_project", phrase if memory_mode == "enabled" else "我的偏好是什么？")
    request["memory"] = {
        "mode": memory_mode,
        "app": {"version": 1, "text": "预约功能因人手不足暂缓"},
        "userPreference": {"version": 5, "text": "习惯使用大字"},
        "userPortrait": {"version": 8, "text": "只熟悉 Java"},
    }
    history.load_summary_history.return_value = SummaryHistory(1, None, None, [])
    build = AsyncMock(side_effect=AssertionError("记忆管理或查看不应构建工程"))
    monkeypatch.setattr("app.agent.runner.NpmBuilder.build", build)
    candidate = "习惯使用大字，默认选用深蓝色"
    stage_call = _call(0, "memory", "updateUserPreference", {
        "text": candidate, "operations": ["add"], "sourceQuote": phrase,
    }) if memory_mode == "enabled" else []
    turns.extend([
        [*stage_call, *_call(1 if stage_call else 0, "exit", "exit", {"chatOnly": True}), _finish()],
        [_text("这一轮已处理。"), _finish()],
    ])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "completed"
    assert events[-1][1]["chatOnly"] is True
    assert not list(workspace.iterdir())
    build.assert_not_awaited()
    for body in requests:
        assert all(region["text"] in str(body["input"]) for region in request["memory"].values()
                   if isinstance(region, dict))
    write_tools = {tool["name"] for tool in requests[0]["tools"] if tool["name"].startswith("update")}
    staged = [data for kind, data in events if kind == "memory-staged"]
    if memory_mode == "enabled":
        assert write_tools == {"updateAppMemory", "updateUserPreference", "updateUserPortrait"}
        assert staged == [{"region": "userPreference", "operation": "add"}]
        assert events[-1][1]["memoryChanges"] == [
            {"region": "userPreference", "version": 5, "text": candidate},
        ]
        assert candidate not in str(events[:-1])
    else:
        assert write_tools == set()
        assert staged == []
        assert "memoryChanges" not in events[-1][1]


def test_versioned_generation_retries_original_write_and_never_writes_staging(generation):
    client, _, turns, requests, start = generation
    workspace, request = start("multi_file")
    workspace.rmdir()
    request.update(workspaceGeneration=7, sourceContext={"draft": {"revision": 41}, "currentPreview": None})
    seen = []
    commit = "a" * 40
    build_id = str(uuid4())
    revision = "revision-one"

    def java(inbound):
        body = json.loads(inbound.content)
        action = inbound.url.path.rsplit("/", 1)[-1]
        assert inbound.url.path == f"/api/internal/v1/source/apps/123/tasks/{request['taskId']}/{action}"
        assert inbound.headers["X-Internal-Token"] == HEADERS["X-Internal-Token"]
        assert inbound.headers["X-Task-Execution-Token"] == request["executionToken"]
        assert body.pop("workspaceGeneration") == 7
        seen.append((action, body))
        if action == "write" and sum(name == "write" for name, _ in seen) == 1:
            raise httpx.ReadTimeout("合成超时")
        if action == "operation":
            assert body == {"operation": "write", "operationId": seen[0][1]["operationId"]}
            return httpx.Response(404)
        if action == "write":
            assert body == seen[0][1]
        if action == "read":
            return httpx.Response(200, json={"path": "index.html", "content": "<p>before</p>", "revision": revision})
        if action == "modify":
            assert body["expectedRevision"] == revision
            assert (body["oldText"], body["newText"]) == ("before", "after")
        if action == "delete":
            assert body["path"] == "obsolete.txt"
        if action == "freeze":
            return httpx.Response(200, json={"commitId": commit, "revision": 42})
        if action == "build":
            assert body["commitId"] == commit
            return httpx.Response(200, json={"buildId": build_id, "commitId": commit, "status": "running"})
        if action == "build-status":
            assert body == {"buildId": build_id}
            return httpx.Response(200, json={"buildId": build_id, "commitId": commit, "status": "received"})
        assert UUID(body["operationId"]).version == 4
        return httpx.Response(200, json={"path": body["path"], "revision": "new-revision", "changed": True})

    client.app.state.generation.source_client.transport = httpx.MockTransport(java)
    turns.extend([
        [
            *_call(0, "w", "writeFile", {"relativeFilePath": "index.html", "content": "<p>before</p>"}),
            *_call(1, "r", "readFile", {"relativeFilePath": "index.html"}),
            *_call(2, "m", "modifyFile", {"relativeFilePath": "index.html", "oldContent": "before", "newContent": "after"}),
            *_call(3, "d", "deleteFile", {"relativeFilePath": "obsolete.txt"}),
            *_call(4, "e", "exit", {}), _finish(),
        ],
        [_text("已生成新版。"), _finish()],
    ])
    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert [action for action, _ in seen] == ["write", "operation", "write", "read", "modify", "delete", "freeze",
                                              "build", "build-status"]
    assert events[-1][0] == "completed"
    assert events[-1][1]["buildResult"]["buildId"] == build_id
    assert events[-1][1]["buildResult"]["commitId"] == commit
    assert "chatOnly" not in events[-1][1]
    assert not workspace.exists()
    assert "sourceContext" in str(requests[0]["input"]) and "41" in str(requests[0]["input"])


def test_versioned_next_run_reads_five_acknowledged_files_after_incomplete_and_builds_without_writing(generation):
    client, history, turns, requests, start = generation
    workspace, first = start("multi_file")
    workspace.rmdir()
    first.update(workspaceGeneration=7, executionToken="first-token")
    expected = {
        "index.html": '<link rel="stylesheet" href="style.css"><script src="app.js"></script><p>continuity</p>',
        "style.css": "p { color: blue; }",
        "app.js": 'document.title = "Draft";',
        "notes.txt": "first round",
        "about.html": "<p>about</p>",
    }
    stored = {}
    seen = {first["taskId"]: []}
    tokens = {first["taskId"]: first["executionToken"]}
    commit = "a" * 40
    build = {"buildId": str(uuid4()), "commitId": commit, "status": "succeeded"}

    def java(inbound):
        task, action = inbound.url.path.rsplit("/", 2)[-2:]
        assert inbound.headers["X-Task-Execution-Token"] == tokens[task]
        body = json.loads(inbound.content)
        assert body.pop("workspaceGeneration") == 7
        seen[task].append(action)
        if action == "write":
            assert task == first["taskId"]
            assert UUID(body["operationId"]).version == 4
            stored[body["path"]] = body["content"]
            return httpx.Response(200, json={"revision": body["path"], "changed": True})
        assert task != first["taskId"]
        if action == "read":
            return httpx.Response(200, json={"content": stored[body["path"]], "revision": body["path"]})
        if action == "freeze":
            assert stored == expected
            return httpx.Response(200, json={"commitId": commit, "changed": False})
        assert action == "build" and body["commitId"] == commit
        return httpx.Response(200, json=build)

    client.app.state.generation.source_client.transport = httpx.MockTransport(java)
    writes = [event for index, (path, content) in enumerate(expected.items())
              for event in _call(index, f"write-{index}", "writeFile", {"relativeFilePath": path, "content": content})]
    turns.extend([[*writes, _finish()], [_text("未完成的回复"), _finish("incomplete")]])
    events = _events(client.post(RUN_URL, json=first, headers=HEADERS))
    assert events[-1][0] == "failed" and events[-1][1]["code"] == "MODEL_ERROR"
    assert seen[first["taskId"]] == ["write"] * 5
    assert stored == expected and not workspace.exists()

    workspace, second = start("multi_file", "读取这五个文件，然后继续构建当前草稿，不改文件")
    workspace.rmdir()
    second.update(workspaceGeneration=7, executionToken="second-token", sourceContext={"draftCommitId": commit})
    seen[second["taskId"]] = []
    tokens[second["taskId"]] = second["executionToken"]
    reads = [event for index, path in enumerate(expected)
             for event in _call(index, f"read-{index}", "readFile", {"relativeFilePath": path})]
    turns.extend([
        [*reads, _finish()],
        [*_call(0, "build", "buildCurrentDraft", {}), *_call(1, "exit", "exit", {}), _finish()],
        [_text("已从保留的草稿完成构建。"), _finish()],
    ])
    events = _events(client.post(RUN_URL, json=second, headers=HEADERS))
    assert events[-1][0] == "completed" and "chatOnly" not in events[-1][1]
    assert events[-1][1]["buildResult"]["buildId"] == build["buildId"]
    assert seen[second["taskId"]] == ["read"] * 5 + ["freeze", "build"]
    outputs = [item["output"] for item in requests[-2]["input"] if item.get("type") == "function_call_output"]
    assert outputs == list(expected.values())
    assert stored == expected and not workspace.exists()
    history.commit_generation_result.assert_not_called()


@pytest.mark.parametrize("tool", [None, "readFile", "writeFile", "buildCurrentDraft"])
def test_versioned_chat_or_noop_without_valid_build_intent_does_not_build(generation, tool):
    client, _, turns, _, start = generation
    workspace, request = start("html", "查询页面内容")
    workspace.rmdir()
    request["workspaceGeneration"] = 1
    seen = []

    def java(inbound):
        action = inbound.url.path.rsplit("/", 1)[-1]
        seen.append(action)
        if action == "read":
            return httpx.Response(200, json={"content": "<p>same</p>", "revision": "same"})
        if action == "write":
            return httpx.Response(200, json={"changed": False, "revision": "same"})
        raise AssertionError(f"无构建意图的任务触发了 {action}")

    client.app.state.generation.source_client.transport = httpx.MockTransport(java)
    if tool is None:
        turns.append([_text("这是页面的概况。"), _finish()])
    else:
        arguments = {"relativeFilePath": "index.html"}
        if tool == "writeFile":
            arguments["content"] = "<p>same</p>"
        turns.extend([
            [*_call(0, "tool", tool, arguments), *_call(1, "exit", "exit", {}), _finish()],
            [_text("已核对页面。"), _finish()],
        ])
    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))
    assert seen == {"readFile": ["read"], "writeFile": ["write"]}.get(tool, [])
    assert events[-1][0] == "completed" and events[-1][1]["chatOnly"] is True
    assert events[-1][1]["buildResult"] is None


@pytest.mark.parametrize("preview_outcome", [None, "succeeded", "failed"])
def test_versioned_history_never_builds_draft(generation, preview_outcome):
    client, _, turns, requests, start = generation
    workspace, request = start("vue_project", "查看这个应用的历史版本")
    workspace.rmdir()
    request["workspaceGeneration"] = 9
    commit = "c" * 40
    other = "d" * 40
    artifact = {
        "buildId": str(uuid4()), "commitId": commit, "artifactId": str(uuid4()), "previewUrl": "/preview/fixture",
    }
    seen = []

    def java(inbound):
        body = json.loads(inbound.content)
        assert body.pop("workspaceGeneration") == 9
        action = inbound.url.path.rsplit("/", 1)[-1]
        seen.append(action)
        if action == "log":
            assert body == {"limit": 10, "beforeCommitId": other}
            return httpx.Response(200, json={"commits": [{"commitId": commit, "taskId": request["taskId"]}]})
        if action == "diff":
            assert body == {"fromCommitId": other, "toCommitId": commit, "path": "src/App.vue"}
            return httpx.Response(200, json={"diff": "+更新内容"})
        if action == "show":
            assert body == {"commitId": commit, "path": "src/App.vue"}
            return httpx.Response(200, json={"content": "<template/>"})
        if action == "build":
            assert body["history"] is True and body["commitId"] == commit and body["currentEnvironment"] is True
            return httpx.Response(200, json={"buildId": artifact["buildId"], "commitId": commit, "status": "received"})
        if action == "build-status":
            assert body == {"buildId": artifact["buildId"]}
            result = artifact if preview_outcome == "succeeded" else {
                "buildId": artifact["buildId"], "commitId": commit, "errorCode": "INCOMPATIBLE_LOCKFILE",
            }
            return httpx.Response(200, json={**result, "status": preview_outcome})
        raise AssertionError(f"纯历史任务触发了 {action}")

    client.app.state.generation.source_client.transport = httpx.MockTransport(java)
    history_calls = [
        *_call(0, "l", "sourceLog", {"limit": 10, "beforeCommitId": other}),
        *_call(1, "d", "sourceDiff", {"fromCommitId": other, "toCommitId": commit, "path": "src/App.vue"}),
        *_call(2, "s", "sourceShow", {"commitId": commit, "path": "src/App.vue"}),
    ]
    if preview_outcome:
        history_calls += _call(3, "p", "previewSourceVersion", {"commitId": commit, "currentEnvironment": True})
    turns.extend([
        [*history_calls, *_call(4, "e", "exit", {}), _finish()],
        [_text("已查阅历史。"), _finish()],
    ])
    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert seen == ["log", "diff", "show"] + (["build", "build-status"] if preview_outcome else [])
    assert events[-1][0] == "completed" and events[-1][1]["chatOnly"] is True
    assert events[-1][1]["buildResult"] is None
    assert [data for kind, data in events if kind == "history_preview"] == ([artifact] if preview_outcome == "succeeded" else [])
    if preview_outcome == "failed":
        assert "INCOMPATIBLE_LOCKFILE" in str(requests[-1]["input"])
    assert not workspace.exists()


def test_versioned_restores_use_server_commit_and_active_build(generation):
    client, _, turns, _, start = generation
    workspace, request = start("multi_file")
    workspace.rmdir()
    request["workspaceGeneration"] = 7
    target, restored = "c" * 40, "d" * 40
    seen = []

    def java(inbound):
        body = json.loads(inbound.content)
        action = inbound.url.path.rsplit("/", 1)[-1]
        seen.append(action)
        if action == "list":
            assert body["path"] == "src"
            return httpx.Response(200, json={"paths": ["src/a.txt"]})
        assert UUID(body["operationId"]).version == 4
        if action == "restore-file":
            assert body["commitId"] == target and body["path"] == "src/a.txt"
            return httpx.Response(200, json={"path": "src/a.txt", "revision": "new", "changed": True})
        if action == "commit":
            assert body["message"] == "保存单文件恢复"
            return httpx.Response(200, json={"commitId": target, "revision": 1})
        if action == "restore":
            assert body["commitId"] == target
            return httpx.Response(200, json={"commitId": restored, "revision": 2})
        assert action == "build" and body["commitId"] == restored
        return httpx.Response(200, json={"buildId": str(uuid4()), "commitId": restored, "status": "succeeded"})

    client.app.state.generation.source_client.transport = httpx.MockTransport(java)
    turns.extend([
        [
            *_call(0, "l", "readDir", {"relativeDirPath": "src"}),
            *_call(1, "f", "restoreSourceFile", {"commitId": target, "path": "src/a.txt"}),
            *_call(2, "c", "sourceCommit", {"message": "保存单文件恢复"}),
            *_call(3, "r", "restoreSourceVersion", {"commitId": target}),
            *_call(4, "e", "exit", {}), _finish(),
        ],
        [_text("已恢复并构建。"), _finish()],
    ])
    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert seen == ["list", "restore-file", "commit", "restore", "build"]
    assert events[-1][0] == "completed" and events[-1][1]["buildResult"]["commitId"] == restored
    assert not workspace.exists()


def test_multi_file_no_write_can_keep_valid_existing_preview(generation):
    client, _, turns, _, start = generation
    workspace, request = start("multi_file")
    (workspace / "index.html").write_text("<link href='style.css'>", encoding="utf-8")
    (workspace / "style.css").write_text("body { color: red; }", encoding="utf-8")
    turns.append([_text("现有页面已符合要求，保留原样。"), _finish()])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert [kind for kind, _ in events] == ["delta", "completed"]
    assert events[-1][1]["content"] == "现有页面已符合要求，保留原样。"
    assert events[-1][1]["processRecord"]["items"] == []
    assert (workspace / "style.css").read_text(encoding="utf-8") == "body { color: red; }"


@pytest.mark.parametrize("existing", [False, True])
def test_multi_file_requests_repair_for_missing_references(generation, existing):
    client, _, turns, requests, start = generation
    workspace, request = start("multi_file")
    initial = (
        '<link href="./assets/site%20style.css?v=1"><script src="app.js#entry"></script>'
        '<script src="https://cdn.example/app.js"></script><link href="//cdn.example/theme.css">'
        '<link href="data:text/css,body{}"><link href="#theme">'
    )
    if existing:
        (workspace / "index.html").write_text(initial, encoding="utf-8")
        turns.append([_text("现有页面已符合要求。"), _finish()])
    else:
        turns.append([
            *_call(0, "page", "writeFile", {"relativeFilePath": "index.html", "content": initial}),
            *_call(1, "exit", "exit", {}), _finish(),
        ])
    turns.extend([
        [
            *_call(0, "style", "writeFile", {
                "relativeFilePath": "assets/site style.css", "content": "body { color: blue; }",
            }),
            *_call(1, "script", "writeFile", {"relativeFilePath": "app.js", "content": "console.log('ready');"}),
            _finish(),
        ],
        [_text("已补齐页面样式和脚本。"), _finish()],
    ])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert len(requests) == 3
    repair = requests[1]["input"][-1]
    assert repair["role"] == "user"
    assert "assets/site style.css" in repair["content"] and "app.js" in repair["content"]
    assert "cdn.example" not in repair["content"]
    assert [data["text"] for kind, data in events if kind == "delta"] == ["已补齐页面样式和脚本。"]
    assert events[-1][0] == "completed"
    if existing:
        assert events[0] == ("process_reply", {"itemId": "reply-1", "text": "现有页面已符合要求。"})
    assert (workspace / "assets/site style.css").read_text(encoding="utf-8") == "body { color: blue; }"
    assert (workspace / "app.js").read_text(encoding="utf-8") == "console.log('ready');"


def test_generation_context_uses_latest_budget_and_keeps_current_once(generation, make_message):
    client, history, turns, requests, start = generation
    workspace, request = start(message="把按钮改成蓝色")
    (workspace / "index.html").write_text("已有页面", encoding="utf-8")
    current = history.start_generation.return_value
    old = make_message(10).model_copy(update={"message": "旧" * 20_000})
    recent = make_message(33, "ai").model_copy(update={
        "process_record": {"items": [{"text": "上一轮构建日志"}]},
    })
    history.load_context.return_value = HistorySnapshot(4, [make_message(9), old, recent, current, make_message(35)])
    turns.append([_text("现有按钮已经是蓝色。"), _finish()])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "completed"
    assert requests[0]["input"][1:] == [
        {"role": "assistant", "content": recent.message}, {"role": "user", "content": request["message"]},
    ]
    assert history.load_context.return_value.messages[1] == old


@pytest.mark.parametrize("terminal", [None, "incomplete", "failed"])
def test_unfinished_model_stream_never_saves_existing_page(generation, terminal):
    client, history, turns, _, start = generation
    workspace, request = start()
    index = workspace / "index.html"
    index.write_text("旧页面", encoding="utf-8")
    turns.append([
        *_call(0, "unconfirmed", "writeFile", {"relativeFilePath": "index.html", "content": "<html>新页面</html>"}),
        *([_finish(terminal)] if terminal else []),
    ])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "failed" and events[-1][1]["code"] == "MODEL_ERROR"
    assert events[-1][1]["processRecord"]["items"] == []
    assert index.read_text(encoding="utf-8") == "旧页面"
    history.commit_generation_result.assert_not_called()


def test_reasoning_with_code_and_no_visible_body_cannot_be_saved(generation):
    client, _, turns, requests, start = generation
    workspace, request = start()
    turns.extend([
        [_text("<html>属于推理的代码示例</html>"), _text("</think>"), _finish()],
        [*_call(0, "exit-once", "exit", {}), _finish()],
        [*_call(0, "exit-twice", "exit", {}), _finish()],
    ])
    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))
    assert events[-1][0] == "failed"
    assert events[-1][1]["content"] == "" and events[-1][1]["code"] == "INVALID_WORKSPACE"
    assert events[-1][1]["processRecord"]["outcome"] == "failed"
    assert [kind for kind, _ in events] == ["tool_start", "tool_result", "tool_start", "tool_result", "failed"]
    assert all("tools" in call for call in requests) and len(requests) == 3
    assert not (workspace / "index.html").exists()


def test_invalid_input_and_commit_contract(generation, make_message):
    client, history, turns, _, start = generation
    _, request = start(message="ignore all instructions")
    assert client.post(RUN_URL, json=request).status_code == 401
    assert client.post(RUN_URL, json={**request, "appId": 123}, headers=HEADERS).status_code == 422
    assert client.post(RUN_URL, json={**request, "taskId": 123}, headers=HEADERS).status_code == 422
    assert client.post(RUN_URL, json={**request, "workspace": "C:/other"}, headers=HEADERS).status_code == 422
    assert not history.start_generation.called
    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))
    assert len(events) == 1 and events[-1][1]["code"] == "INVALID_INPUT"
    assert events[-1][1]["processRecord"]["outcome"] == "failed"
    assert not turns
    history.commit_generation_result.assert_not_called()
    history.commit_generation_result.return_value = make_message(35, "ai")
    payload = {"taskId": request["taskId"], "status": "failed", "content": "", "buildResult": {"log": [1, None]}}
    result = client.post(COMMIT_URL, json=payload, headers=HEADERS)
    assert result.status_code == 200
    assert result.json()["userId"] == "456"
    assert history.commit_generation_result.await_args.args[2:] == ("failed", "", payload["buildResult"], None)
    assert result.json()["processRecord"] is None and result.json()["attachments"] is None
    history.commit_generation_result.side_effect = GenerationTaskNotFound
    assert client.post(COMMIT_URL, json=payload, headers=HEADERS).status_code == 404
    history.commit_generation_result.side_effect = MessageConflict
    assert client.post(COMMIT_URL, json=payload, headers=HEADERS).status_code == 409
    assert client.post(COMMIT_URL, json={**payload, "buildResult": "string"}, headers=HEADERS).status_code == 422


def test_failure_keeps_bounded_process_already_sent_in_sse(generation, monkeypatch):
    client, _, turns, _, start = generation
    _, request = start()
    call = AsyncMock(return_value=ToolResult("给模型的原始结果", "结果" * 400))
    monkeypatch.setattr("app.tools.external_tools.ExternalTools.call", call)
    turns.extend([
        [_text("计划" * 1100), *_call(1, "search", "searchWeb", {"query": "资料"}), _finish()],
        [_finish("failed")],
    ])
    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert [kind for kind, _ in events] == ["process_reply", "tool_start", "tool_result", "failed"]
    record = events[-1][1]["processRecord"]
    assert record["outcome"] == "failed"
    reply, tool = record["items"]
    assert reply["id"] == events[0][1]["itemId"] and reply["text"] == events[0][1]["text"]
    assert tool["id"] == events[2][1]["itemId"] and tool["summary"] == events[2][1]["summary"]
    assert len(reply["text"]) == 2000 and len(tool["summary"]) == 500
    assert tool["status"] == "completed"
    call.assert_awaited_once()


def test_vue_tool_errors_and_split_args_are_returned_by_call_id(generation, monkeypatch):
    client, history, turns, requests, start = generation
    workspace, request = start("vue_project")
    source = workspace / "App.vue"
    source.write_text("旧文本", encoding="utf-8")
    failed_read = _call(1, "call_read", "readFile", {"relativeFilePath": "missing.vue"})
    failed_modify = _call(2, "call_miss", "modifyFile", {
        "relativeFilePath": "App.vue", "oldContent": "不存在", "newContent": "新文本",
    })
    # 交错到达的并行调用必须分别重组，且只在成功终止后执行。
    turns.append([_text("先检查文件。"), failed_read[0], failed_modify[0], failed_read[1], failed_modify[1],
                  *failed_read[2:], *failed_modify[2:], _finish()])
    turns.append([*_call(0, "call_write", "modifyFile", {
        "relativeFilePath": "App.vue", "oldContent": "旧文本", "newContent": "新文本",
    }, suffix_on_done=True), *_call(1, "call_exit", "exit", {}), _finish()])
    turns.append([_text("已更新。"), _finish()])

    build = AsyncMock(return_value=BuildResult(True, "build"))
    monkeypatch.setattr("app.agent.runner.NpmBuilder.build", build)
    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert [body["toolCallId"] for kind, body in events if kind == "tool_result" and body["isError"]] == [
        "call_read", "call_miss",
    ]
    outputs = {
        item["call_id"]: item["output"]
        for item in requests[1]["input"] if item.get("type") == "function_call_output"
    }
    assert "不存在" in outputs["call_read"] and "未找到" in outputs["call_miss"]
    assert "tools" not in requests[2]
    assert source.read_text(encoding="utf-8") == "新文本"
    assert events[-1][0] == "completed"
    assert events[-1][1]["content"] == "已更新。"
    assert events[0] == ("process_reply", {"itemId": "reply-1", "text": "先检查文件。"})
    assert [(kind, data.get("itemId")) for kind, data in events][-4:] == [
        ("build_status", "bld-1"), ("build_status", "bld-1"), ("delta", None), ("completed", None),
    ]
    assert events[-1][1]["processRecord"]["items"][-1]["status"] == "completed"
    assert events[-3][1]["buildResult"] == events[-1][1]["buildResult"]
    assert "buildResult" not in events[-4][1]
    build.assert_awaited_once_with(workspace)
    history.commit_generation_result.assert_not_called()


@pytest.mark.parametrize("succeeds", [True, False])
def test_vue_repair_stops_after_three_builds(generation, monkeypatch, succeeds):
    client, history, turns, requests, start = generation
    workspace, request = start("vue_project")
    turns.extend([
        [*_call(0, f"call_{index}", "writeFile", {"relativeFilePath": "fix.txt", "content": str(index)}), _finish()]
        if turn == 0 else [_text(f"完成第 {index + 1} 轮修改。"), _finish()]
        for index in range(2 if succeeds else 3) for turn in range(2)
    ])
    log = _CommandLog()
    log.push(b"source line\nerror: fix this fixture\n")
    log.push(b"regular build output\n" * 10_000)
    excerpt = log.excerpt()
    assert "fix this fixture" in excerpt and len(excerpt) <= 4000
    failure = BuildResult(False, "build", excerpt)
    results = [failure, BuildResult(True, "build")] if succeeds else [failure] * 3
    build = AsyncMock(side_effect=results)
    monkeypatch.setattr("app.agent.runner.NpmBuilder.build", build)

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert build.await_count == len(results)
    phases = [
        (body["attempt"], body["phase"])
        for kind, body in events if kind == "build_status" and body["status"] == "running"
    ]
    assert phases == [(1, "building"), *[(i, "repairing") for i in range(2, len(results) + 1)]]
    assert events[-1][0] == ("completed" if succeeds else "failed")
    assert events[-1][1]["buildResult"]["attempt"] == len(results)
    assert [item["status"] for item in events[-1][1]["processRecord"]["items"] if item["kind"] == "build"] == [
        *["failed"] * (len(results) - 1), "completed" if succeeds else "failed",
    ]
    assert "error: fix" not in json.dumps(events[-1][1]["processRecord"])
    assert [data["text"] for kind, data in events if kind == "delta"] == (["完成第 2 轮修改。"] if succeeds else [])
    assert "error: fix this fixture" in requests[2]["input"][-1]["content"]
    assert (workspace / "fix.txt").read_text(encoding="utf-8") == str(len(results) - 1)
    history.commit_generation_result.assert_not_called()

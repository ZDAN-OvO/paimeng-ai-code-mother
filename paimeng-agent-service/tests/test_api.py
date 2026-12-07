import json
from functools import partial
from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_openai import ChatOpenAI

from app.api.dependencies import get_history
from app.db.history_repository import HistoryPage
from app.main import create_app
from app.routing.type_router import InvalidRouteOutput, parse_code_gen_type

HEADERS = {"X-Internal-Token": "test_internal_token"}
ROUTE = "/internal/v1/routing/code-gen-type"
MESSAGES = "/internal/v1/apps/123/messages"
RUN = "/internal/v1/generation/runs"


@pytest.mark.parametrize("patch", [
    {"inputImageUrl": "https://fixture.test/image?q-signature=mock-private"},
    {"url": "https://fixture.test/image?q-signature=mock-private"},
    {"url": "/api/app/chat/images/23/content"},
    {"id": 12}, {"id": "9223372036854775808"}, {"mimeType": "image/svg+xml"},
    {"sizeBytes": 5 * 1024 * 1024 + 1}, {"width": 16_000, "height": 16_000},
])
def test_image_attachment_contract_rejects_signed_or_invalid_values(settings, patch):
    history = AsyncMock()
    app = create_app(settings)
    app.dependency_overrides[get_history] = lambda: history
    images = [{
        "id": "12", "url": "/api/app/chat/images/12/content", "mimeType": "image/png",
        "width": 1, "height": 1, "sizeBytes": 68, **patch,
    }]
    common = {"message": "做个网页", "userId": "456", "taskId": str(uuid4()), "attachments": images}
    with TestClient(app) as client:
        history_error = client.post(MESSAGES, json={**common, "messageType": "user"}, headers=HEADERS)
        run_error = client.post(RUN, json={
            **common, "appId": "123", "codeGenType": "html", "executionToken": "lease-fixture",
        }, headers=HEADERS)

    assert history_error.status_code == run_error.status_code == 422
    assert "mock-private" not in history_error.text + run_error.text
    assert "lease-fixture" not in run_error.text
    history.start_generation.assert_not_called()
    history.register_generation_user.assert_not_called()


def test_images_require_runtime_token_and_history_forbids_it(settings):
    app = create_app(settings)
    history = AsyncMock()
    app.dependency_overrides[get_history] = lambda: history
    common = {"message": "参考图片", "userId": "456", "taskId": str(uuid4()), "attachments": [{
        "id": "12", "url": "/api/app/chat/images/12/content", "mimeType": "image/png",
        "width": 1, "height": 1, "sizeBytes": 68,
    }]}
    run = {**common, "appId": "123", "codeGenType": "html"}
    with TestClient(app) as client:
        assert client.post(RUN, json=run, headers=HEADERS).status_code == 422
        assert client.post(RUN, json={**run, "executionToken": "  "}, headers=HEADERS).status_code == 422
        assert client.post(RUN, json={
            **run, "executionToken": "lease-fixture", "attachments": common["attachments"] * 2,
        }, headers=HEADERS).status_code == 422
        response = client.post(MESSAGES, json={
            **common, "messageType": "user", "executionToken": "lease-fixture",
        }, headers=HEADERS)
        assert response.status_code == 422 and "lease-fixture" not in response.text
    history.start_generation.assert_not_called()
    history.register_generation_user.assert_not_called()


@pytest.mark.parametrize(
    ("model_output", "expected"),
    [
        (" HTML\n", "html"),
        ("multi_file", "multi_file"),
        ("<think>比较 HTML 和多文件</think>\nVUE_PROJECT", "vue_project"),
        ("比较 HTML 和多文件\n</think>\nVUE_PROJECT", "vue_project"),
    ],
)
def test_parse_route(model_output, expected):
    assert parse_code_gen_type(model_output) == expected


@pytest.mark.parametrize("model_output", ["", "html or multi_file", "html；这是解释", "<think>html", "思考</think>html；这是解释"])
def test_reject_route_outside_allowlist(model_output):
    with pytest.raises(InvalidRouteOutput):
        parse_code_gen_type(model_output)


def test_admin_filter_preserves_java_paging_and_assistant_alias(settings, make_message):
    message = make_message(1900000000000000001, "ai")
    history = AsyncMock()
    history.repository.admin_page.return_value = HistoryPage([message], 11)
    app = create_app(settings)
    app.dependency_overrides[get_history] = lambda: history

    with TestClient(app) as client:
        response = client.post(
            "/internal/v1/admin/messages/page",
            json={"appId": "123", "userId": 456, "messageType": "assistant", "pageNum": 2},
            headers=HEADERS,
        )

    assert response.status_code == 200
    assert response.json() == {
        "records": [{
            "id": "1900000000000000001",
            "appId": "123",
            "userId": "456",
            "messageType": "ai",
            "message": message.message,
            "createTime": "2026-11-25T21:32:01",
            "updateTime": "2026-11-25T21:32:01",
            "isDelete": 0,
            "processRecord": None,
            "attachments": None,
        }],
        "totalRow": 11,
    }
    history.repository.admin_page.assert_awaited_once_with(
        page=2, page_size=10, message_id=None, app_id=123, user_id=456, message_type="ai",
        message=None, before=None, sort_field="createTime", ascending=False,
    )


def test_health_token_and_cursor_validation(settings):
    with TestClient(create_app(settings)) as client:
        assert client.get("/health").json() == {"status": "ok"}
        assert client.get(MESSAGES).status_code == 401
        assert client.get(MESSAGES, headers={"X-Internal-Token": "other"}).status_code == 401
        for query in ("pageSize=51", "lastId=42", "lastCreateTime=2026-11-25T21:32:01.123"):
            assert client.get(f"{MESSAGES}?{query}", headers=HEADERS).status_code == 422


@pytest.mark.parametrize(
    ("output", "finish_status", "expected_status"),
    [
        ("MULTI_FILE", "completed", 200),
        ("思考两种类型。\n</think>\nMULTI_FILE", "completed", 200),
        ("Use html.", "completed", 502),
        ("html", "incomplete", 502),
    ],
)
def test_route_uses_responses_stream_and_checks_model_output(
    settings, monkeypatch, output, finish_status, expected_status
):
    requests = []

    def respond(request: httpx.Request) -> httpx.Response:
        requests.append((request.url.path, json.loads(request.content)))
        events = [
            {
                "type": "response.output_text.delta",
                "sequence_number": 0,
                "item_id": "msg_1",
                "output_index": 0,
                "content_index": 0,
                "delta": output,
            },
            {
                "type": f"response.{finish_status}",
                "sequence_number": 1,
                "response": {
                    "id": "resp_1",
                    "object": "response",
                    "created_at": 0,
                    "model": "test-model",
                    "status": finish_status,
                    "output": [],
                },
            },
        ]
        return httpx.Response(
            200,
            headers={"Content-Type": "text/event-stream"},
            text="".join(f"data: {json.dumps(event)}\n\n" for event in events),
        )

    client = httpx.AsyncClient(transport=httpx.MockTransport(respond))
    monkeypatch.setattr("app.model.ChatOpenAI", partial(ChatOpenAI, http_async_client=client))
    with TestClient(create_app(settings)) as api:
        response = api.post(ROUTE, json={"initPrompt": "创建两个简单静态页"}, headers=HEADERS)
        assert api.post(ROUTE, json={"initPrompt": "  "}, headers=HEADERS).status_code == 422

    assert response.status_code == expected_status, response.text
    if expected_status == 200:
        assert response.json() == {"codeGenType": "multi_file"}
    [(path, payload)] = requests
    assert path == "/v1/responses"
    assert payload["model"] == settings.model_name
    assert payload["stream"] is True
    assert payload["store"] is False
    assert {"max_input_tokens", "max_output_tokens", "max_tokens", "max_completion_tokens"}.isdisjoint(payload)


def test_audit_history_is_lightweight_and_detail_is_addressable(settings, make_message):
    detail = {
        "kind": "tool", "toolName": "readFile", "arguments": "{}", "output": "源码",
        "outputFormat": "code", "filePath": "index.html", "truncated": False,
    }
    step = {
        "id": "tc-1", "kind": "tool", "toolName": "readFile",
        "status": "completed", "hasDetail": True, "detail": detail,
    }
    record = {"items": [step, {"id": "legacy", "kind": "tool"}], "truncated": True}
    message = make_message(42, "ai").model_copy(update={"process_record": record})
    history = AsyncMock()
    history.repository.app_page.return_value = HistoryPage([message], 1)
    history.repository.admin_page.return_value = HistoryPage([message], 1)
    history.repository.get_process_step_detail.side_effect = (
        lambda app_id, message_id, step_id: step if (app_id, message_id, step_id) == (123, 42, "tc-1") else None
    )
    app = create_app(settings)
    app.dependency_overrides[get_history] = lambda: history

    with TestClient(app) as client:
        pages = [
            client.get(MESSAGES, headers=HEADERS),
            client.post("/internal/v1/admin/messages/page", headers=HEADERS, json={}),
        ]
        for page in pages:
            process = page.json()["records"][0]["processRecord"]
            assert process["truncated"] is True
            assert all("detail" not in item for item in process["items"])
            assert [item["hasDetail"] for item in process["items"]] == [True, False]
        url = f"{MESSAGES}/42/process-steps"
        assert client.get(f"{url}/tc-1", headers=HEADERS).json() == {
            "messageId": "42", "stepId": "tc-1", "kind": "tool", "status": "completed", "detail": detail,
        }
        assert client.get(f"{url}/legacy", headers=HEADERS).status_code == 404
        for invalid in ("bad%20id", "bad%2Fid", "s" * 129):
            assert client.get(f"{url}/{invalid}", headers=HEADERS).status_code == 422
        assert client.get(url.replace("/123/", "/124/") + "/tc-1", headers=HEADERS).status_code == 404
        assert client.get(f"{url}/tc-1").status_code == 401
    assert message.process_record["items"][0]["detail"] == detail


def test_commit_accepts_500_steps_independently_of_producer(settings, make_message):
    history = AsyncMock()
    history.commit_generation_result.return_value = make_message(42, "ai")
    app = create_app(settings)
    app.dependency_overrides[get_history] = lambda: history
    items = [{"id": f"tc-{i}", "kind": "tool", "summary": "完成"} for i in range(501)]
    record = {
        "version": 1, "outcome": "success", "durationMs": 0,
        "startedAt": "2026-12-07T00:00:00Z", "finishedAt": "2026-12-07T00:00:00Z",
    }
    payload = {"taskId": str(uuid4()), "status": "success", "content": "完成", "buildResult": None}
    with TestClient(app) as client:
        for limit in (201, 500, 501):
            process = {**record, "items": items[:limit]}
            history.commit_generation_result.reset_mock()
            response = client.post(
                f"{MESSAGES}/commit-result", headers=HEADERS, json={**payload, "processRecord": process},
            )
            assert response.status_code == (422 if limit == 501 else 200)
            if limit == 501:
                history.commit_generation_result.assert_not_awaited()
            else:
                assert history.commit_generation_result.await_args.args[-1] == process


@pytest.mark.parametrize("patch", [
    {"toolName": "x" * 129},
    {"target": "中" * 342},
    {"hasDetail": "true"},
    {"detail": {"kind": "tool"}},
    {"extra": "x"},
])
def test_commit_rejects_invalid_audit_metadata_without_writing(settings, patch):
    history = AsyncMock()
    app = create_app(settings)
    app.dependency_overrides[get_history] = lambda: history
    item = {
        "id": "tc-1", "kind": "tool", "toolName": "writeFile", "status": "completed",
        "hasDetail": True, "detail": {
            "kind": "tool", "toolName": "writeFile", "arguments": "{}", "output": "成功",
            "outputFormat": "text", "truncated": False,
        }, **patch,
    }
    record = {
        "version": 1, "outcome": "success", "durationMs": 0, "items": [item],
        "startedAt": "2026-12-07T00:00:00Z", "finishedAt": "2026-12-07T00:00:00Z",
    }
    payload = {
        "taskId": str(uuid4()), "status": "success", "content": "完成", "buildResult": None, "processRecord": record,
    }
    with TestClient(app) as client:
        response = client.post(f"{MESSAGES}/commit-result", headers=HEADERS, json=payload)
    assert response.status_code == 422
    history.commit_generation_result.assert_not_awaited()


@pytest.mark.parametrize(("kind", "value"), [
    ("build", "\x01" * 204_800),  # 原文合法上限内，紧凑 JSON 转义后超过单步预算。
    ("build", "a" * 204_801),
    ("build", "\x00"),
    ("tool", "a" * 24_001),
])
def test_commit_rejects_audit_field_or_single_detail_overflow(settings, kind, value):
    history = AsyncMock()
    app = create_app(settings)
    app.dependency_overrides[get_history] = lambda: history
    step = {"id": "audit-1", "kind": kind, "status": "completed", "hasDetail": True}
    if kind == "tool":
        step["toolName"] = "writeFile"
        step["detail"] = {
            "kind": "tool", "toolName": "writeFile", "arguments": "{}", "output": value,
            "outputFormat": "text", "truncated": False,
        }
    else:
        step["detail"] = {"kind": "build", "stage": "build", "log": value, "truncated": False}
    record = {
        "version": 1, "outcome": "success", "durationMs": 0, "items": [step],
        "startedAt": "2026-12-07T00:00:00Z", "finishedAt": "2026-12-07T00:00:00Z",
    }
    payload = {
        "taskId": str(uuid4()), "status": "success", "content": "完成", "buildResult": None, "processRecord": record,
    }
    with TestClient(app) as client:
        response = client.post(f"{MESSAGES}/commit-result", headers=HEADERS, json=payload)
    assert response.status_code == 422
    history.commit_generation_result.assert_not_awaited()

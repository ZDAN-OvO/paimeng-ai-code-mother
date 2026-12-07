import json
from uuid import uuid4

import httpx
import pytest

from app.api.dependencies import get_history
from app.db.history_repository import message_cursor
from app.main import create_app
from app.process_record import MAX_AUDIT_BUILD_LOG_BYTES, MAX_PROCESS_RECORD_BYTES, json_size

pytestmark = pytest.mark.integration


async def test_full_budget_jsonb_commit_light_pages_and_private_lookup(settings, service):
    app_id = 123
    task_id = uuid4()
    await service.start_generation(app_id, 456, task_id, "生成预览")
    await service.load_context(app_id)
    marked = "独有构建审计␀"
    escaped = (r'\"' + "\n\t") * 51_200
    assert len(escaped.encode()) == MAX_AUDIT_BUILD_LOG_BYTES

    def step(attempt, log):
        return {
            "id": f"bld-{attempt}", "kind": "build", "attempt": attempt, "status": "completed",
            "hasDetail": True, "detail": {"kind": "build", "stage": "build", "log": log, "truncated": True},
        }

    steps = [step(i, escaped) for i in range(1, 21)] + [step(21, marked)]
    record = {
        "version": 1, "outcome": "success", "durationMs": 12,
        "startedAt": "2026-12-07T00:00:00Z", "finishedAt": "2026-12-07T00:00:01Z",
        "items": steps,
    }
    remaining = MAX_PROCESS_RECORD_BYTES - json_size(record)
    steps[-1]["detail"]["log"] += "\\" * (remaining // 2) + "x" * (remaining % 2)
    assert json_size(record) == MAX_PROCESS_RECORD_BYTES
    assert len(steps[-1]["detail"]["log"].encode()) < MAX_AUDIT_BUILD_LOG_BYTES

    app = create_app(settings)
    app.state.settings = settings
    app.dependency_overrides[get_history] = lambda: service
    messages = f"/internal/v1/apps/{app_id}/messages"
    credentials = {"X-Internal-Token": settings.internal_api_token.get_secret_value()}
    build_result = {"attempt": 21, "success": True, "step": "build", "log": ""}
    payload = {
        "taskId": str(task_id), "status": "success", "content": "已生成",
        "processRecord": record, "buildResult": build_result,
    }
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test", headers=credentials,
    ) as client:
        steps[-1]["detail"]["log"] += "x"
        rejected = await client.post(f"{messages}/commit-result", json=payload)
        assert rejected.status_code == 422
        assert await service.repository.version(app_id) == 1
        steps[-1]["detail"]["log"] = steps[-1]["detail"]["log"][:-1]

        committed = await client.post(f"{messages}/commit-result", json=payload)
        assert committed.status_code == 200
        result = committed.json()
        assert result["processRecord"] == record
        detail_url = f"{messages}/{result['id']}/process-steps/bld-21"
        assert (await client.get(detail_url)).json() == {
            "messageId": result["id"], "stepId": "bld-21", "kind": "build",
            "status": "completed", "detail": steps[-1]["detail"],
        }
        assert (await client.get(detail_url.replace("/123/", "/124/"))).status_code == 404

        for page in [
            await client.get(messages),
            await client.post("/internal/v1/admin/messages/page", json={"appId": app_id}),
        ]:
            assert page.status_code == 200 and len(page.content) < 5_000
            items = page.json()["records"][0]["processRecord"]["items"]
            assert len(items) == 21 and all(item["hasDetail"] and "detail" not in item for item in items)

        later = await service.append(app_id, 456, "user", "继续更新")
        snapshot = await service.repository.snapshot(app_id)
        summary = await service.repository.summary_history(app_id, message_cursor(later))
        assert all(row.process_record is None for row in snapshot.messages)
        assert all(row.message.process_record is None for row in summary.rows)
        cached = await service.memory.observe(app_id)
        assert cached.messages and all(row.process_record is None for row in cached.messages)
        assert marked not in json.dumps([row.model_dump() for row in cached.messages], default=str, ensure_ascii=False)

        assert (await client.delete(f"/internal/v1/apps/{app_id}/history")).status_code == 204
        assert (await client.get(detail_url)).status_code == 404

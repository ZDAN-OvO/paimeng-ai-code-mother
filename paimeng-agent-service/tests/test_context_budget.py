import asyncio
import json
from unittest.mock import AsyncMock

import httpx
import pytest
from langchain_openai import ChatOpenAI

from app.agent.context_budget import MESSAGE_OVERHEAD, MIN_IMAGE_TOKENS, OMITTED_RESULT, REQUEST_OVERHEAD
from app.agent.responses import ResponsesModel
from app.agent.session_context import MAX_SUMMARY_OUTPUT, SUMMARY_PROMPT, SessionCompactor
from app.builder.npm_builder import BuildResult
from app.db.history_repository import HistorySnapshot, SummaryHistory, SummaryRow, message_cursor
from app.tools.sensitive_urls import SensitiveURLs
from test_generation import ATTACHMENT, HEADERS, RUN_URL, _call, _events, _finish, _text, generation


def memory(mode, app="", preference="", portrait=""):
    return {
        "mode": mode,
        "app": {"text": app, "version": 1},
        "userPreference": {"text": preference, "version": 2},
        "userPortrait": {"text": portrait, "version": 0},
    }


def sections(request, name):
    return [
        value[name] for item in request["input"]
        if isinstance(content := item.get("content"), str) and content.startswith("{")
        and name in (value := json.loads(content))
    ]


def check_budgets(requests, maximum=16_000):
    for request in requests:
        images = sum(
            part["type"] == "input_image" for item in request["input"]
            if isinstance(content := item.get("content"), list) for part in content
        )
        encoded = json.dumps(request, ensure_ascii=False, separators=(",", ":"))
        reserved_output = maximum // 4
        if request["input"][0]["content"] == SUMMARY_PROMPT:
            reserved_output = min(MAX_SUMMARY_OUTPUT, reserved_output)
        assert {"max_input_tokens", "max_output_tokens", "max_tokens", "max_completion_tokens"}.isdisjoint(request)
        assert (
            len(encoded) + len(request["input"]) * MESSAGE_OVERHEAD + REQUEST_OVERHEAD
            + images * MIN_IMAGE_TOKENS + reserved_output <= maximum
        )


def test_read_only_snapshot_and_history_roles_remain_separate(generation, make_message):
    client, history, turns, requests, start = generation
    workspace, request = start(message="继续改预约流程")
    (workspace / "index.html").write_text("已有页面", encoding="utf-8")
    request["memory"] = memory("read-only", portrait="只熟悉 Java")
    old_user = make_message(30).model_copy(update={"message": "以后按钮默认绿色"})
    old_assistant = make_message(31, "ai").model_copy(update={
        "message": "预约还没开放", "process_record": {"items": [{"text": "构建日志绝密"}]},
    })
    history.load_context.return_value = HistorySnapshot(3, [old_user, old_assistant])
    turns.append([_text("继续讨论预约。"), _finish()])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "completed"
    assert sections(requests[0], "longTermMemory") == [{"app": "", "userPreference": "", "userPortrait": "只熟悉 Java"}]
    assert sections(requests[0], "sessionHistory") == [[
        {"role": "user", "content": "以后按钮默认绿色"},
        {"role": "assistant", "content": "预约还没开放"},
    ]]
    assert "不能作为当前长期规则" in requests[0]["input"][0]["content"]
    assert requests[0]["input"][-1] == {"role": "user", "content": request["message"]}
    assert "构建日志绝密" not in str(requests[0])
    history.load_summary_history.assert_not_awaited()
    check_budgets(requests)


def test_enabled_summarizes_entire_old_turn_in_order_then_uses_saved_context(generation, make_message):
    client, history, turns, requests, start = generation
    workspace, request = start(message="预约下一步怎么接？")
    (workspace / "index.html").write_text("已有页面", encoding="utf-8")
    request["memory"] = memory("enabled", app="支持键盘")
    old = make_message(1).model_copy(update={
        "message": "运营说首版预约延期。" + "旧讨论" * 6_000 + "末句要保留。",
    })
    old_reply = make_message(2, "ai").model_copy(update={"message": "好的。Authorization: Bearer fixturesecret"})
    recent = make_message(33).model_copy(update={"message": "下次再开预约。"})
    snapshot = SummaryHistory(3, None, None, [SummaryRow(old), SummaryRow(old_reply), SummaryRow(recent)])
    history.load_summary_history.return_value = snapshot
    history.save_summary.return_value = True
    turns.extend([
        [_text("运营团队建议首版预约延期。"), _finish()],
        [_text("首版预约延期，后续安排待定。"), _finish()],
        [_text("按之前的决定继续讨论。"), _finish()],
    ])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "completed"
    history.save_summary.assert_awaited_once_with(
        123, snapshot, message_cursor(old_reply), "首版预约延期，后续安排待定。",
    )
    fragments = [entry for body in requests[:-1] for batch in sections(body, "sessionHistory") for entry in batch]
    assert "".join(row["content"] for row in fragments if row["messageId"] == old.id) == old.message
    assert fragments[-1]["role"] == "assistant" and "fixturesecret" not in str(fragments)
    assert sections(requests[1], "sessionSummary") == ["运营团队建议首版预约延期。"]
    assert sections(requests[-1], "sessionSummary") == ["首版预约延期，后续安排待定。"]
    assert sections(requests[-1], "sessionHistory") == [[{"role": "user", "content": recent.message}]]
    assert sections(requests[-1], "longTermMemory")[0]["app"] == "支持键盘"
    history.load_context.assert_not_awaited()
    check_budgets(requests)


def test_requests_keep_image_memory_build_error_and_drop_oversized_tool_pairs(generation, monkeypatch):
    client, _, turns, requests, start = generation
    workspace, request = start("vue_project", message="修复前端")
    request["memory"] = memory("read-only", app="支持键盘")
    request["attachments"] = [ATTACHMENT]
    signed = "https://private-gateway.test/object?signature=fixture"
    client.app.state.generation.image_client.transport = httpx.MockTransport(
        lambda _: httpx.Response(200, json={"images": [{"id": ATTACHMENT["id"], "inputImageUrl": signed}]}),
    )
    build = AsyncMock(side_effect=[BuildResult(False, "build", "只保留这个构建错误"), BuildResult(True, "build")])
    monkeypatch.setattr("app.agent.runner.NpmBuilder.build", build)
    turns.extend([
        [*_call(0, "write", "writeFile", {
            "relativeFilePath": "App.vue", "content": "<!--" + "大的工具参数" * 3_000 + "-->",
        }), *_call(1, "exit-first", "exit", {}), _finish()],
        [*_call(0, "fix", "writeFile", {"relativeFilePath": "App.vue", "content": "<template>已修复</template>"}),
         *_call(1, "exit-second", "exit", {}), _finish()],
        [_text("已修复。"), _finish()],
    ])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "completed"
    assert build.await_count == 2 and "已修复" in (workspace / "App.vue").read_text(encoding="utf-8")
    assert "只保留这个构建错误" in str(requests[1]["input"])
    for body in requests:
        assert sections(body, "longTermMemory")[0]["app"] == "支持键盘"
        assert signed in str(body["input"]) and request["message"] in str(body["input"])
        calls = {row["call_id"] for row in body["input"] if row.get("type") == "function_call"}
        outputs = {row["call_id"] for row in body["input"] if row.get("type") == "function_call_output"}
        assert calls == outputs
        assert "write" not in calls and "exit-first" not in calls
    assert {"fix", "exit-second"} == {
        row["call_id"] for row in requests[-1]["input"] if row.get("type") == "function_call"
    }
    check_budgets(requests)


def test_latest_read_remains_after_older_large_output_is_shortened(generation):
    client, _, turns, requests, start = generation
    workspace, request = start("multi_file")
    (workspace / "index.html").write_text("<p>首页</p>", encoding="utf-8")
    (workspace / "old.txt").write_text("第一项简称\n" + "旧" * 5_000, encoding="utf-8", newline="\n")
    (workspace / "new.txt").write_text("新" * 5_000, encoding="utf-8")
    turns.extend([
        [*_call(0, "old", "readFile", {"relativeFilePath": "old.txt"}), _finish()],
        [*_call(0, "new", "readFile", {"relativeFilePath": "new.txt"}), _finish()],
        [_text("检查完成，保留现有页面。"), _finish()],
    ])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "completed"
    outputs = {
        row["call_id"]: row["output"] for row in requests[-1]["input"] if row.get("type") == "function_call_output"
    }
    assert outputs["old"].startswith("第一项简称\n")
    assert outputs["old"].endswith(OMITTED_RESULT)
    assert "旧" * 5_000 not in outputs["old"]
    assert "新" * 5_000 in outputs["new"]
    check_budgets(requests)


@pytest.mark.parametrize("too_large", ["text", "images"])
def test_required_input_fails_before_gateway_request(generation, too_large):
    client, history, _, requests, start = generation
    _, request = start(message="很长" * 500 if too_large == "text" else "查看图片")
    request["memory"] = memory("enabled")
    if too_large == "text":
        request["memory"] = memory("enabled", "a" * 4096, "b" * 4096, "c" * 4096)
    else:
        request["attachments"] = [
            {**ATTACHMENT, "id": str(i), "url": f"/api/app/chat/images/{i}/content", "width": 1024, "height": 1024} for i in range(1, 10)
        ]

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "failed"
    assert events[-1][1]["code"] == "CONTEXT_BUDGET_EXCEEDED"
    assert requests == []
    history.load_summary_history.assert_not_awaited()


@pytest.fixture
def compaction(make_message):
    model = ResponsesModel(ChatOpenAI(model="test-model", api_key="fixture-key"))
    model.token_count = len
    history = AsyncMock()
    old = make_message(2).model_copy(update={"message": "一个很长的问题" * 400})
    recent = make_message(3, "ai")
    snapshot = SummaryHistory(5, "旧摘要", message_cursor(make_message(1)), [SummaryRow(old), SummaryRow(recent)])
    history.load_summary_history.return_value = snapshot
    return SessionCompactor(model, 1_400, SensitiveURLs()), history, snapshot, make_message(5)


@pytest.mark.parametrize("failure", ["timeout", "blank", "cancel", "conflict"])
async def test_summary_failure_or_conflict_keeps_only_valid_history(compaction, monkeypatch, failure):
    compactor, history, snapshot, current = compaction
    started = asyncio.Event()
    finished = asyncio.Event()
    calls = 0

    async def stream(turn, items, tools):
        nonlocal calls
        calls += 1
        if calls == 2 and failure == "cancel":
            started.set()
            try:
                await asyncio.Future()
            finally:
                finished.set()
        if calls == 2 and failure == "timeout":
            raise TimeoutError
        yield turn.visible.push(" " if calls == 2 and failure == "blank" else "阶段摘要", final=True)

    monkeypatch.setattr(compactor.model, "stream", stream)
    if failure == "conflict":
        fresh = SummaryHistory(6, "并发请求已保存的有效摘要", message_cursor(snapshot.rows[-1].message), [])
        history.load_summary_history.side_effect = [snapshot, fresh]
        history.save_summary.return_value = False
    if failure == "cancel":
        task = asyncio.create_task(compactor.load(history, current, 100))
        await asyncio.wait_for(started.wait(), 2)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert finished.is_set()
    else:
        summary, blocks = await compactor.load(history, current, 100)
        if failure == "conflict":
            assert summary == fresh.summary and blocks == []
            history.save_summary.assert_awaited_once()
        else:
            assert summary == snapshot.summary
            assert [message for block in blocks for message in block.messages] == [row.message for row in snapshot.rows]
    if failure != "conflict":
        history.save_summary.assert_not_awaited()
    assert calls >= 2


async def test_consecutive_compactions_use_only_uncovered_turns(compaction, make_message, monkeypatch):
    compactor, history, first, current = compaction
    sent = []

    async def stream(turn, items, tools):
        sent.append(items)
        yield turn.visible.push("新摘要", final=True)

    monkeypatch.setattr(compactor.model, "stream", stream)
    history.save_summary.return_value = True
    summary, _ = await compactor.load(history, current, 400)
    assert summary == "新摘要"
    first_boundary = history.save_summary.await_args.args[2]
    assert first_boundary == message_cursor(first.rows[-1].message)

    later = make_message(6).model_copy(update={"message": "等待确认新主题。" + "讨论" * 500})
    later_reply = make_message(7, "ai")
    second = SummaryHistory(7, summary, first_boundary, [SummaryRow(later), SummaryRow(later_reply)])
    history.load_summary_history.return_value = second
    sent.clear()
    await compactor.load(history, make_message(8), 400)
    assert sections({"input": sent[0]}, "sessionSummary") == ["新摘要"]
    summarized_ids = {
        row["messageId"] for batch in sent for section in sections({"input": batch}, "sessionHistory") for row in section
    }
    assert summarized_ids == {later.id, later_reply.id}
    assert history.save_summary.await_args.args[1:3] == (second, message_cursor(later_reply))


def test_large_recent_read_keeps_excerpt_and_call_pair(generation):
    client, _, turns, requests, start = generation
    workspace, request = start("multi_file")
    (workspace / "index.html").write_text("<p>首页</p>", encoding="utf-8")
    (workspace / "recent.txt").write_text("文件开头" + "大" * 16_000, encoding="utf-8")
    turns.extend([
        [*_call(0, "recent", "readFile", {"relativeFilePath": "recent.txt"}), _finish()],
        [_text("已查看最近文件。"), _finish()],
    ])

    events = _events(client.post(RUN_URL, json=request, headers=HEADERS))

    assert events[-1][0] == "completed"
    call, output = requests[-1]["input"][-2:]
    assert call["type"] == "function_call" and output["type"] == "function_call_output"
    assert call["call_id"] == output["call_id"] == "recent"
    assert output["output"].startswith("文件开头") and OMITTED_RESULT in output["output"]
    check_budgets(requests)

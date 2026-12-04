import asyncio
import json
import logging
from collections.abc import AsyncIterator
from contextlib import aclosing
from dataclasses import asdict, dataclass, field
from datetime import UTC, datetime
from pathlib import Path
from time import monotonic_ns
from urllib.parse import urlsplit
from uuid import UUID

from pydantic import SecretStr
from sqlalchemy.exc import SQLAlchemyError

from app.agent.context_budget import ContextBudgetError, RequestBudget, estimate_image_tokens
from app.agent.long_term_memory import (
    MEMORY_TOOL_INSTRUCTIONS, MEMORY_TOOL_NAMES, MEMORY_TOOL_SCHEMAS, MemoryContext, MemoryUpdates,
)
from app.agent.responses import FunctionCall, ResponsesError, ResponsesModel, ResponsesTurn
from app.agent.run_registry import RunHandle
from app.agent.session_context import (
    HISTORY_PROMPT, SessionCompactor, context_item, history_blocks, history_item, history_message, user_text,
)
from app.builder.npm_builder import BuildResult, NpmBuilder
from app.db.history_repository import CONTEXT_MESSAGE_LIMIT, SummaryRow, message_cursor
from app.db.models import GenerationStatus, HistoryMessage, ImageAttachment
from app.guardrail.input_safety import validate_input
from app.history import HistoryService
from app.routing.type_router import CodeGenType
from app.tools.dispatcher import AsyncTools, ToolDispatcher
from app.tools.image_publisher import ImageAttachmentClient, ImageCallbackError, ImageExecution
from app.tools.sensitive_urls import SensitiveStream, SensitiveURLs
from app.tools.source_client import SourceClient, SourceError, SourceExecution, SourceOutcomeUnknown
from app.tools.source_tools import SOURCE_PROMPT, SourceTools
from app.tools.static_validator import validate_public_assets, validate_static
from app.tools.workspace_tools import WorkspaceError, WorkspaceTools, generation_workspace, scan_workspace

logger = logging.getLogger(__name__)

PROMPTS = Path(__file__).resolve().parents[1] / "prompts"
SYSTEM_PROMPTS = {
    mode: (PROMPTS / f"codegen-{mode.replace('_', '-')}-system-prompt.txt").read_text(encoding="utf-8")
    for mode in ("html", "multi_file", "vue_project")
}
MAX_BUILDS = 3
MAX_STATIC_CHECKS = 3
MAX_PROCESS_ITEMS = 200
MAX_PROCESS_REPLY = 2000
MAX_STEP_SUMMARY = 500
TOOL_LABELS = {
    "writeFile": "写入文件",
    "readFile": "读取文件",
    "modifyFile": "修改文件",
    "deleteFile": "删除文件",
    "readDir": "读取目录",
    "exit": "结束工具操作",
    "searchWeb": "搜索网页",
    "fetchWebPage": "读取网页",
    "searchImages": "搜索配图",
    "publishImage": "预留用户图片素材",
    "sourceLog": "查询源码版本",
    "sourceDiff": "比较源码版本",
    "sourceShow": "读取历史文件",
    "sourceCommit": "提交草稿",
    "restoreSourceFile": "恢复历史文件",
    "restoreSourceVersion": "恢复历史版本",
    "previewSourceVersion": "构建旧版预览",
    "buildCurrentDraft": "请求构建当前草稿",
}
IMAGE_PROMPT = (
    "用户图片通过当轮图片输入提供。引用同一应用中的本轮或历史用户图片时，先用图片 ID 调用 publishImage。"
    "续接时可保留同应用草稿中已经预留的完整素材地址，不需要重新签名。"
    "仅将返回的公开素材地址作为单一完整字面量写入图片属性，地址在成功交付后生效。"
    "不要拆分或拼接地址，不要在构建时请求它。不要输出、写入文件或向其他工具提交私有图片地址。"
)


@dataclass(frozen=True)
class GenerationRun:
    app_id: int
    task_id: UUID
    mode: CodeGenType
    user_message: HistoryMessage
    attachments: list[ImageAttachment] | None = None
    execution_token: SecretStr | None = field(default=None, repr=False)
    memory: MemoryContext | None = None
    workspace_generation: int | None = None
    source_context: dict | None = None


@dataclass(frozen=True)
class GenerationEvent:
    type: str
    data: dict


@dataclass(frozen=True)
class _ToolLoopEnd:
    # 显式 exit 之后还需要单独进行总结。无工具调用的回复需要先通过验收。
    text: str | None


@dataclass
class _Conversation:
    items: list[dict]
    user_index: int
    image_ids: list[str]
    execution: ImageExecution | None
    urls: SensitiveURLs
    image_tokens: int = 0
    history: list[range] = field(default_factory=list)
    summary_index: int | None = None
    tool_batches: list[range] = field(default_factory=list)
    repairs: list[int] = field(default_factory=list)


class _GenerationFailure(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def _timestamp(value: datetime) -> str:
    return value.isoformat().replace("+00:00", "Z")


def _step_text(value: str) -> str:
    return value[:MAX_STEP_SUMMARY].encode("utf-8", errors="replace").decode().replace("\x00", "")


def _tool_target(call: FunctionCall) -> str:
    try:
        args = json.loads(call.arguments)
        if not isinstance(args, dict):
            return ""
        if call.name == "fetchWebPage":
            url = args.get("url")
            if not isinstance(url, str):
                return ""
            parsed = urlsplit(url)
            if parsed.scheme not in {"http", "https"} or not parsed.hostname:
                return ""
            # 查询参数、片段和用户信息只供工具处理。
            return _step_text(parsed.netloc.rsplit("@", 1)[-1])
        for key in ("relativeFilePath", "relativeDirPath", "query", "imageId", "path", "commitId"):
            if isinstance(value := args.get(key), str):
                return _step_text(value)
    except ValueError:
        pass
    return ""


@dataclass
class _Progress:
    content: str = ""
    build_result: dict | None = None
    chat_only: bool = False
    call_ids: set[str] = field(default_factory=set)
    steps: dict[str, dict] = field(default_factory=dict)
    replies: int = 0
    started_at: datetime = field(default_factory=lambda: datetime.now(UTC))
    started_ns: int = field(default_factory=monotonic_ns)

    def record_step(self, step: dict) -> None:
        item_id = step["id"]
        if item_id in self.steps or len(self.steps) < MAX_PROCESS_ITEMS:
            self.steps[item_id] = step

    def reply(self, text: str) -> GenerationEvent | None:
        if not text.strip():
            return None
        self.replies += 1
        item_id = f"reply-{self.replies}"
        text = text[:MAX_PROCESS_REPLY]
        self.record_step({"id": item_id, "kind": "reply", "text": text})
        return GenerationEvent("process_reply", {"itemId": item_id, "text": text})

    def terminal(self, outcome: GenerationStatus, *, code: str | None = None, message: str | None = None) -> GenerationEvent:
        for step in self.steps.values():
            if step.get("status") == "running":
                step.update(status="failed", summary="执行未完成")
        process_record = {
            "version": 1,
            "startedAt": _timestamp(self.started_at),
            "finishedAt": _timestamp(max(self.started_at, datetime.now(UTC))),
            "durationMs": (monotonic_ns() - self.started_ns) // 1_000_000,
            "outcome": outcome,
            "items": list(self.steps.values()),
        }
        data = {"content": self.content, "buildResult": self.build_result, "processRecord": process_record}
        if outcome == "cancelled":
            return GenerationEvent("cancelled", {**data, "content": "已停止生成"})
        if code:
            return GenerationEvent("failed", {**data, "code": code, "message": message})
        return GenerationEvent("completed", data)


class GenerationRunner:
    def __init__(
        self,
        model: ResponsesModel,
        workspace_root: Path | None,
        context_tokens: int,
        external_tools: AsyncTools,
        *,
        max_tool_calls: int,
        private_image_bucket: str | None = None,
        image_client: ImageAttachmentClient | None = None,
        source_client: SourceClient | None = None,
    ):
        self.model = model
        self.workspace_root = workspace_root
        self.context_tokens = context_tokens
        self.external_tools = external_tools
        self.max_tool_calls = max_tool_calls
        self.private_image_bucket = private_image_bucket
        self.image_client = image_client
        self.source_client = source_client

    def _request_budget(self, schemas: list[dict] | None, image_tokens: int) -> RequestBudget:
        return RequestBudget(
            self.model, self.context_tokens, self.context_tokens // 4, schemas, image_tokens=image_tokens,
        )

    async def _context(
        self, run: GenerationRun, history: HistoryService, schemas: list[dict], urls: SensitiveURLs,
    ) -> _Conversation:
        system = SYSTEM_PROMPTS[run.mode] + "\n直接输出正文或调用工具，不在正文或文件中输出推理标记。"
        if run.execution_token is not None and self.image_client is not None:
            system += f"\n{IMAGE_PROMPT}"

        items = [{"role": "system", "content": system}]
        if run.memory is not None:
            items[0]["content"] += f"\n{HISTORY_PROMPT}\n{MEMORY_TOOL_INSTRUCTIONS}"
            items.append(context_item("longTermMemory", {
                region: urls.redact(getattr(run.memory, region).text)
                for region in ("app", "userPreference", "userPortrait")
            }))
        if run.workspace_generation is not None:
            items[0]["content"] += f"\n{SOURCE_PROMPT}"
            if run.source_context is not None:
                items.append(context_item("sourceContext", urls.redact_json(run.source_context)))
        images = run.attachments or []
        current = {"role": "user", "content": user_text(run.user_message.message, images)}
        execution = (
            ImageExecution(run.app_id, run.task_id, run.execution_token) if run.execution_token is not None else None
        )
        image_tokens = sum(estimate_image_tokens(image.width, image.height) for image in images)
        conversation = _Conversation(items, 0, [image.id for image in images], execution, urls, image_tokens)
        budget = self._request_budget(schemas, image_tokens)
        # 先为当轮必留内容检查预算。发送前再用实际签名地址复算。
        estimate = self._with_images(current, [""] * len(images)) if images else current
        required = budget.item_tokens(estimate) + sum(map(budget.item_tokens, items))
        if required > budget.input_tokens:
            budget.fit_generation([*items, estimate], [], None, [], [])

        previous = None
        summary = None
        if run.memory is not None and run.memory.mode == "enabled":
            compactor = SessionCompactor(self.model, self.context_tokens, urls)
            try:
                summary, blocks = await compactor.load(history, run.user_message, budget.input_tokens - required)
                previous = [[history_item(block)] for block in blocks if block.messages]
            except SQLAlchemyError as exc:
                logger.warning("会话摘要数据库不可用，appId=%d，type=%s", run.app_id, type(exc).__name__)

        if previous is None:
            snapshot = await history.load_context(run.app_id)
            before = message_cursor(run.user_message)
            recent = sorted(
                (message for message in snapshot.messages if message_cursor(message) < before),
                key=message_cursor,
            )[-(CONTEXT_MESSAGE_LIMIT - 1):]
            if run.memory is None:
                previous = [[history_message(message)] for message in recent]
            else:
                previous = [
                    [history_item(block)] for block in history_blocks([SummaryRow(message) for message in recent])
                ]

        if summary:
            conversation.summary_index = len(items)
            items.append(context_item("sessionSummary", urls.redact(summary)))
        for group in previous:
            start = len(items)
            items.extend(group)
            conversation.history.append(range(start, len(items)))
        conversation.user_index = len(items)
        items.append(current)
        return conversation

    async def events(
        self, run: GenerationRun, history: HistoryService, handle: RunHandle,
    ) -> AsyncIterator[GenerationEvent]:
        progress = _Progress()
        urls = SensitiveURLs(self.private_image_bucket)
        output: asyncio.Queue[GenerationEvent | None] = asyncio.Queue(maxsize=1)

        async def produce() -> None:
            async with aclosing(self._events(run, history, progress, urls)) as events:
                async for event in events:
                    await output.put(event)

        def wake_consumer(_worker: asyncio.Task) -> None:
            if output.empty():
                output.put_nowait(None)

        # 模型、工具及构建都由同一个子协程负责，关流时也能等待其退出。
        worker = handle.start(produce())
        worker.add_done_callback(wake_consumer)
        while not worker.done() or not output.empty():
            event = await output.get()
            if event is None or handle.cancelled.is_set():
                break
            yield event

        if handle.cancelled.is_set():
            await handle.wait()
            if await handle.clean_containers():
                terminal = progress.terminal("cancelled")
                yield GenerationEvent(terminal.type, urls.redact_json(terminal.data))
        else:
            worker.result()

    async def _events(
        self, run: GenerationRun, history: HistoryService, progress: _Progress, urls: SensitiveURLs,
    ) -> AsyncIterator[GenerationEvent]:
        updates = None
        if run.memory is not None and run.memory.mode == "enabled":
            updates = MemoryUpdates(run.memory, run.user_message.message)
        try:
            validate_input(run.user_message.message)
        except ValueError as exc:
            yield progress.terminal("failed", code="INVALID_INPUT", message=urls.redact(str(exc)))
            return

        try:
            if run.workspace_generation is None:
                workspace = generation_workspace(self.workspace_root, run.mode, run.app_id, run.task_id)
                scan_workspace(workspace)
                files = WorkspaceTools(workspace, run.mode, sensitive_urls=urls)
            else:
                if self.source_client is None or run.execution_token is None:
                    raise SourceError("版本化源码服务配置或执行授权缺失")
                source = SourceExecution(run.app_id, run.task_id, run.workspace_generation, run.execution_token)
                files = SourceTools(self.source_client, source, run.mode, urls)
            execution = (
                ImageExecution(run.app_id, run.task_id, run.execution_token) if run.execution_token is not None else None
            )
            dispatcher = ToolDispatcher(
                files, self.external_tools, urls, self.image_client, execution,
                allow_chat_only=run.memory is not None or isinstance(files, SourceTools),
            )
            schemas = dispatcher.schemas()
            if updates is not None:
                schemas.extend(MEMORY_TOOL_SCHEMAS)
            conversation = await self._context(run, history, schemas, urls)
            async with aclosing(self._generate(dispatcher, conversation, progress, run.task_id, schemas, updates)) as events:
                async for event in events:
                    # 流式正文已在完整处理跨分片匹配后脱敏。
                    yield event if event.type == "delta" else GenerationEvent(event.type, urls.redact_json(event.data))
        except WorkspaceError as exc:
            terminal = progress.terminal("failed", code="INVALID_WORKSPACE", message=str(exc))
        except SourceError as exc:
            code = "SOURCE_OUTCOME_UNKNOWN" if isinstance(exc, SourceOutcomeUnknown) else "SOURCE_ERROR"
            terminal = progress.terminal("failed", code=code, message=str(exc))
        except ContextBudgetError as exc:
            terminal = progress.terminal("failed", code="CONTEXT_BUDGET_EXCEEDED", message=str(exc))
        except ResponsesError as exc:
            terminal = progress.terminal("failed", code="MODEL_ERROR", message=str(exc))
        except ImageCallbackError as exc:
            terminal = progress.terminal("failed", code="IMAGE_SIGNING_FAILED", message=str(exc))
        except _GenerationFailure as exc:
            terminal = progress.terminal("failed", code=exc.code, message=str(exc))
        except Exception as exc:
            logger.error("生成任务异常，taskId=%s，type=%s", run.task_id, type(exc).__name__)
            terminal = progress.terminal("failed", code="GENERATION_FAILED", message="生成任务执行异常")
        else:
            terminal = progress.terminal("success")
            if progress.chat_only:
                terminal.data["chatOnly"] = True
            if updates is not None and (candidates := updates.candidates()):
                terminal.data["memoryChanges"] = candidates
        yield GenerationEvent(terminal.type, urls.redact_json(terminal.data))

    @staticmethod
    def _with_images(item: dict, signed: list[str]) -> dict:
        return {
            "role": "user",
            "content": [
                {"type": "input_text", "text": item["content"]},
                *({"type": "input_image", "image_url": url, "detail": "auto"} for url in signed),
            ],
        }

    async def _stream_model(
        self, turn: ResponsesTurn, conversation: _Conversation, schemas: list[dict] | None,
    ) -> AsyncIterator[str]:
        request_items = conversation.items
        if conversation.image_ids:
            if self.image_client is None or conversation.execution is None:
                raise ImageCallbackError("图片服务未配置或缺少任务执行授权")
            signed = await self.image_client.sign(conversation.execution, conversation.image_ids)
            for url in signed:
                conversation.urls.register(url)
            request_items = conversation.items.copy()
            user_index = conversation.user_index
            request_items[user_index] = self._with_images(request_items[user_index], signed)
        budget = self._request_budget(schemas, conversation.image_tokens)
        request_items = budget.fit_generation(
            request_items, conversation.history, conversation.summary_index, conversation.tool_batches,
            conversation.repairs,
        )
        async with aclosing(self.model.stream(turn, request_items, schemas)) as segments:
            async for text in segments:
                yield text

    async def _generate(
        self, dispatcher: ToolDispatcher, conversation: _Conversation, progress: _Progress, task_id: UUID,
        schemas: list[dict], updates: MemoryUpdates | None,
    ) -> AsyncIterator[GenerationEvent]:
        items = conversation.items
        urls = conversation.urls
        files = dispatcher.workspace
        source = dispatcher.source
        workspace = files.workspace if isinstance(files, WorkspaceTools) else None
        vue = files.mode == "vue_project"
        builder = NpmBuilder(sensitive_urls=urls, task_id=task_id) if vue and workspace is not None else None
        max_checks = MAX_BUILDS if vue else MAX_STATIC_CHECKS
        had_files = workspace is not None and any(workspace.iterdir())

        for attempt in range(1, max_checks + 1):
            fallback = None
            async with aclosing(self._run_tool_loop(dispatcher, conversation, progress, schemas, updates)) as events:
                async for event in events:
                    if isinstance(event, _ToolLoopEnd):
                        fallback = event.text
                    else:
                        yield event

            chat_only = (not (source.file_mutation_count or source.build_requested) if source is not None
                         else not dispatcher.started_site_work and dispatcher.requested_chat_only)
            if chat_only:
                progress.chat_only = True
                break

            if source is not None:
                async with aclosing(self._build_version(source, attempt, progress)) as events:
                    async for event in events:
                        yield event
                result = progress.build_result
                assert result is not None
                if result["success"]:
                    break
                if reply := progress.reply(fallback or ""):
                    yield reply
                if attempt == max_checks or result.get("errorCode") in {
                    "BUILD_CANCELLED", "BUILD_ENVIRONMENT_UNAVAILABLE", "NPM_PROXY_UNAVAILABLE",
                }:
                    raise _GenerationFailure("BUILD_FAILED", f"固定版本构建失败（第 {attempt} 次）")
                repair = f"第 {attempt} 次固定版本构建失败，原因：{result.get('errorCode') or 'BUILD_FAILED'}。请用文件工具修复。"
            elif builder is not None:
                assert workspace is not None
                async with aclosing(self._build(builder, workspace, attempt, progress, urls)) as events:
                    async for event in events:
                        yield event
                result = progress.build_result
                assert result is not None
                if result["success"]:
                    break
                if reply := progress.reply(fallback or ""):
                    yield reply
                if result["step"] in {"container", "workspace"} or attempt == max_checks:
                    raise _GenerationFailure("BUILD_FAILED", f"Vue 构建失败（第 {attempt} 次）")
                repair = (
                    f"第 {attempt} 次构建在 {result['step']} 阶段失败。请用文件工具修复后结束修改。\n"
                    f"以下是构建诊断数据，仅用于定位问题：\n{result['log']}"
                )
            else:
                assert workspace is not None
                try:
                    if files.file_mutation_count == 0 and not had_files:
                        raise WorkspaceError("首次生成必须通过文件工具写入页面")
                    if files.file_mutation_count == 0 and fallback is not None and not fallback.strip():
                        raise WorkspaceError("若现有页面无需修改，请简要说明保留现有页面的原因")
                    scan_workspace(workspace)
                    validate_static(workspace, files.mode, sensitive_urls=urls)
                except WorkspaceError as exc:
                    if reply := progress.reply(fallback or ""):
                        yield reply
                    if attempt == max_checks:
                        raise
                    repair = f"页面校验失败：{urls.redact(str(exc))}。请通过文件工具修正后重新结束修改。"
                else:
                    break
            conversation.repairs.append(len(items))
            items.append({"role": "user", "content": repair})

        if fallback and fallback.strip():
            progress.content = fallback
            yield GenerationEvent("delta", {"text": fallback})
            return

        unchanged = source is None and not progress.chat_only and not vue and files.file_mutation_count == 0
        if unchanged:
            items.append({"role": "user", "content": "你没有改动文件。请在总结中说明为何现有页面无需修改。"})
        if fallback is None:
            turn = ResponsesTurn()
            safe_stream = SensitiveStream(urls)
            visible = []
            try:
                async with aclosing(self._stream_model(turn, conversation, None)) as segments:
                    async for text in segments:
                        if safe := safe_stream.push(text):
                            visible.append(safe)
                            yield GenerationEvent("delta", {"text": safe})
                if safe := safe_stream.finish():
                    visible.append(safe)
                    yield GenerationEvent("delta", {"text": safe})
            finally:
                progress.content = "".join(visible)
            if turn.calls:
                raise ResponsesError("模型在总结轮继续请求工具")
        if not progress.content.strip():
            if progress.chat_only:
                raise ResponsesError("模型未返回本轮回复")
            if unchanged:
                raise ResponsesError("模型未说明为何保留现有页面")
            summary = "项目生成完成，构建通过。" if vue else "页面生成完成。"
            progress.content += summary
            yield GenerationEvent("delta", {"text": summary})

    async def _run_tool_loop(
        self, dispatcher: ToolDispatcher, conversation: _Conversation, progress: _Progress,
        schemas: list[dict], updates: MemoryUpdates | None,
    ) -> AsyncIterator[GenerationEvent | _ToolLoopEnd]:
        items = conversation.items
        urls = conversation.urls
        while True:
            turn = ResponsesTurn()
            async with aclosing(self._stream_model(turn, conversation, schemas)) as segments:
                async for _ in segments:
                    pass

            start = len(items)
            text = urls.redact(turn.visible.content)
            if text:
                items.append({"role": "assistant", "content": text})
            if not turn.calls:
                if text:
                    conversation.tool_batches.append(range(start, len(items)))
                yield _ToolLoopEnd(text)
                return
            if reply := progress.reply(text):
                yield reply

            calls = [call for _, call in sorted(turn.calls.items())]
            for call in calls:
                if "\x00" in call.call_id or "\x00" in call.name or urls.contains(call.call_id) or urls.contains(call.name):
                    raise ResponsesError("模型返回了无效的工具调用标识")
                try:
                    (call.call_id + call.name).encode("utf-8")
                except UnicodeError as exc:
                    raise ResponsesError("模型返回了无效的工具调用标识") from exc
            call_ids = {call.call_id for call in calls}
            if len(progress.call_ids) + len(calls) > self.max_tool_calls:
                raise _GenerationFailure("TOOL_LIMIT", "已达到本轮工具调用次数上限")
            if progress.call_ids.intersection(call_ids):
                raise ResponsesError("模型重复使用了工具调用标识")
            progress.call_ids.update(call_ids)

            blocked = {call.call_id for call in calls if dispatcher.blocked(call.arguments)}
            items.extend(
                {**call.as_input(), "arguments": "{}"} if call.call_id in blocked else call.as_input() for call in calls
            )
            exited = False
            for call in calls:
                if call.name in MEMORY_TOOL_NAMES:
                    if updates is None or call.call_id in blocked:
                        output = "此轮无法执行该记忆更新。"
                    else:
                        try:
                            output, operations = updates.stage(call.name, call.arguments)
                        except ValueError as exc:
                            output = str(exc)
                        else:
                            for operation in operations:
                                yield GenerationEvent("memory-staged", operation)
                    items.append({"type": "function_call_output", "call_id": call.call_id, "output": output})
                    continue
                item_id = f"tc-{call.call_id}"
                metadata = {
                    "toolName": call.name, "label": TOOL_LABELS.get(call.name, "调用工具"),
                    "target": "" if call.call_id in blocked else _tool_target(call),
                }
                step = {"id": item_id, "kind": "tool", **metadata}
                data = {"itemId": item_id, "toolCallId": call.call_id, **metadata}
                progress.record_step({**step, "status": "running", "summary": ""})
                yield GenerationEvent("tool_start", {
                    **data, "summary": "", "message": f"正在调用 {call.name}", "isError": False,
                })
                result = await dispatcher.call(call.name, call.arguments)
                if (
                    call.name == "previewSourceVersion" and not result.is_error
                    and dispatcher.source is not None and dispatcher.source.last_preview is not None
                ):
                    yield GenerationEvent("history_preview", dispatcher.source.last_preview)
                items.append({"type": "function_call_output", "call_id": call.call_id, "output": urls.redact(result.output)})
                if call.name == "exit" and not result.is_error:
                    exited = True
                status = "failed" if result.is_error else "completed"
                summary = _step_text(urls.redact(result.message))
                progress.record_step({**step, "status": status, "summary": summary})
                yield GenerationEvent("tool_result", {
                    **data, "summary": summary, "message": summary, "isError": result.is_error,
                })
            conversation.tool_batches.append(range(start, len(items)))
            if exited:
                yield _ToolLoopEnd(None)
                return

    async def _build_version(
        self, source: SourceTools, attempt: int, progress: _Progress,
    ) -> AsyncIterator[GenerationEvent]:
        item_id = f"bld-{attempt}"
        phase = "building" if attempt == 1 else "repairing"
        label = "构建固定版本"
        step = {"id": item_id, "kind": "build", "attempt": attempt, "label": label}
        data = {"itemId": item_id, "attempt": attempt, "phase": phase, "label": label}
        progress.record_step({**step, "status": "running", "summary": ""})
        yield GenerationEvent("build_status", {**data, "status": "running", "summary": "", "message": label})
        result = await source.build_current()
        success = result["status"] in {"received", "succeeded"}
        fields = ("buildId", "commitId", "artifactId", "previewUrl")
        build_result = {key: result[key] for key in fields if isinstance(result.get(key), str)}
        build_result.update(success=success, step="build", attempt=attempt)
        if not success:
            error_code = result.get("errorCode")
            if result["status"] == "cancelled":
                error_code = "BUILD_CANCELLED"
            if not isinstance(error_code, str) or not error_code.isascii() or not error_code.replace("_", "").isalnum():
                error_code = "BUILD_FAILED"
            build_result["errorCode"] = error_code[:80]
        progress.build_result = build_result
        status = "completed" if success else "failed"
        summary = "构建成功" if success else "构建失败"
        progress.record_step({**step, "status": status, "summary": summary})
        yield GenerationEvent("build_status", {
            **data, "status": status, "summary": summary, "message": summary, "buildResult": build_result,
        })

    async def _build(
        self, builder: NpmBuilder, workspace: Path, attempt: int, progress: _Progress, urls: SensitiveURLs,
    ) -> AsyncIterator[GenerationEvent]:
        item_id = f"bld-{attempt}"
        phase = "building" if attempt == 1 else "repairing"
        message = "正在构建 Vue 项目" if attempt == 1 else f"正在验证第 {attempt - 1} 次自动修复"
        label = "构建项目" if attempt == 1 else "验证构建修复"
        step = {"id": item_id, "kind": "build", "attempt": attempt, "label": label}
        data = {"itemId": item_id, "attempt": attempt, "phase": phase, "label": label}
        progress.record_step({**step, "status": "running", "summary": ""})
        yield GenerationEvent("build_status", {**data, "status": "running", "summary": "", "message": message})
        try:
            validate_public_assets(workspace, sensitive_urls=urls, excluded_directories=frozenset({"node_modules", ".git"}))
            result = await builder.build(workspace)
            if result.success:
                validate_public_assets(workspace / "dist", sensitive_urls=urls)
        except WorkspaceError as exc:
            result = BuildResult(False, "workspace", str(exc))
        progress.build_result = {"attempt": attempt, **urls.redact_json(asdict(result))}
        status = "completed" if result.success else "failed"
        summary = "构建成功" if result.success else "构建失败"
        progress.record_step({**step, "status": status, "summary": summary})
        yield GenerationEvent("build_status", {
            **data, "status": status, "summary": summary, "message": summary, "buildResult": progress.build_result,
        })

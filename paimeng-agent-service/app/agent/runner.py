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

from app.agent.responses import FunctionCall, ResponsesError, ResponsesModel, ResponsesTurn
from app.agent.run_registry import RunHandle
from app.builder.npm_builder import BuildResult, NpmBuilder
from app.db.history_repository import CONTEXT_MESSAGE_LIMIT
from app.db.models import GenerationStatus, HistoryMessage, ImageAttachment, ImageReference
from app.guardrail.input_safety import validate_input
from app.history import HistoryService
from app.routing.type_router import CodeGenType
from app.tools.dispatcher import AsyncTools, ToolDispatcher
from app.tools.image_publisher import ImageAttachmentClient, ImageCallbackError, ImageExecution
from app.tools.sensitive_urls import SensitiveStream, SensitiveURLs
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
}
IMAGE_PROMPT = (
    "用户图片通过当轮图片输入提供。引用同一应用中的本轮或历史用户图片时，先用图片 ID 调用 publishImage。"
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
        for key in ("relativeFilePath", "relativeDirPath", "query", "imageId"):
            if isinstance(value := args.get(key), str):
                return _step_text(value)
    except ValueError:
        pass
    return ""


def _user_text(message: str, images: list[ImageAttachment] | list[ImageReference]) -> str:
    if not images:
        return message
    references = "\n".join(f"图片 ID {image.id}：{image.url}" for image in images)
    return f"{message}\n\n用户图片：\n{references}"


@dataclass
class _Progress:
    content: str = ""
    build_result: dict | None = None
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
    ):
        self.model = model
        self.workspace_root = workspace_root
        self.context_tokens = context_tokens
        self.external_tools = external_tools
        self.max_tool_calls = max_tool_calls
        self.private_image_bucket = private_image_bucket
        self.image_client = image_client

    def _context(self, run: GenerationRun, messages: list[HistoryMessage]) -> list[dict]:
        system = SYSTEM_PROMPTS[run.mode] + "\n直接输出正文或调用工具，不在正文或文件中输出推理标记。"
        if run.execution_token is not None and self.image_client is not None:
            system += f"\n{IMAGE_PROMPT}"
        current = _user_text(run.user_message.message, run.attachments or [])
        # 估算模型消息封装的开销，同时为本轮用户消息预留预算。
        budget = self.context_tokens - self.model.token_count(system) - self.model.token_count(current) - 16
        recent = [message for message in messages if message.id < run.user_message.id]
        previous = []
        for message in reversed(recent[-(CONTEXT_MESSAGE_LIMIT - 1):]):
            role = "user" if message.message_type == "user" else "assistant"
            content = _user_text(message.message, message.attachments or []) if role == "user" else message.message
            cost = self.model.token_count(content) + 8
            if cost > budget:
                break
            previous.append({"role": role, "content": content})
            budget -= cost
        return [{"role": "system", "content": system}, *reversed(previous), {"role": "user", "content": current}]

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
        try:
            validate_input(run.user_message.message)
        except ValueError as exc:
            yield progress.terminal("failed", code="INVALID_INPUT", message=urls.redact(str(exc)))
            return

        try:
            workspace = generation_workspace(self.workspace_root, run.mode, run.app_id, run.task_id)
            scan_workspace(workspace)
            snapshot = await history.load_context(run.app_id)
            items = self._context(run, snapshot.messages)
            execution = (
                ImageExecution(run.app_id, run.task_id, run.execution_token) if run.execution_token is not None else None
            )
            conversation = _Conversation(items, len(items) - 1, [image.id for image in run.attachments or []], execution, urls)
            dispatcher = ToolDispatcher(
                WorkspaceTools(workspace, run.mode, sensitive_urls=urls), self.external_tools, urls,
                self.image_client, execution,
            )
            async with aclosing(self._generate(dispatcher, conversation, progress, run.task_id)) as events:
                async for event in events:
                    # 流式正文已在完整处理跨分片匹配后脱敏。
                    yield event if event.type == "delta" else GenerationEvent(event.type, urls.redact_json(event.data))
        except WorkspaceError as exc:
            terminal = progress.terminal("failed", code="INVALID_WORKSPACE", message=str(exc))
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
        yield GenerationEvent(terminal.type, urls.redact_json(terminal.data))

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
            request_items[user_index] = {
                "role": "user",
                "content": [
                    {"type": "input_text", "text": conversation.items[user_index]["content"]},
                    *({"type": "input_image", "image_url": url, "detail": "auto"} for url in signed),
                ],
            }
        async with aclosing(self.model.stream(turn, request_items, schemas)) as segments:
            async for text in segments:
                yield text

    async def _generate(
        self, dispatcher: ToolDispatcher, conversation: _Conversation, progress: _Progress, task_id: UUID,
    ) -> AsyncIterator[GenerationEvent]:
        items = conversation.items
        urls = conversation.urls
        files = dispatcher.workspace
        workspace = files.workspace
        vue = files.mode == "vue_project"
        builder = NpmBuilder(sensitive_urls=urls, task_id=task_id) if vue else None
        max_checks = MAX_BUILDS if vue else MAX_STATIC_CHECKS
        had_files = any(workspace.iterdir())

        for attempt in range(1, max_checks + 1):
            fallback = None
            async with aclosing(self._run_tool_loop(dispatcher, conversation, progress)) as events:
                async for event in events:
                    if isinstance(event, _ToolLoopEnd):
                        fallback = event.text
                    else:
                        yield event

            if builder is not None:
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
            items.append({"role": "user", "content": repair})

        if fallback and fallback.strip():
            progress.content = fallback
            yield GenerationEvent("delta", {"text": fallback})
            return

        unchanged = not vue and files.file_mutation_count == 0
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
            if unchanged:
                raise ResponsesError("模型未说明为何保留现有页面")
            summary = "项目生成完成，构建通过。" if vue else "页面生成完成。"
            progress.content += summary
            yield GenerationEvent("delta", {"text": summary})

    async def _run_tool_loop(
        self, dispatcher: ToolDispatcher, conversation: _Conversation, progress: _Progress,
    ) -> AsyncIterator[GenerationEvent | _ToolLoopEnd]:
        schemas = dispatcher.schemas()
        items = conversation.items
        urls = conversation.urls
        while True:
            turn = ResponsesTurn()
            async with aclosing(self._stream_model(turn, conversation, schemas)) as segments:
                async for _ in segments:
                    pass

            text = urls.redact(turn.visible.content)
            if text:
                items.append({"role": "assistant", "content": text})
            if not turn.calls:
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
                items.append({"type": "function_call_output", "call_id": call.call_id, "output": urls.redact(result.output)})
                if call.name == "exit" and not result.is_error:
                    exited = True
                status = "failed" if result.is_error else "completed"
                summary = _step_text(urls.redact(result.message))
                progress.record_step({**step, "status": status, "summary": summary})
                yield GenerationEvent("tool_result", {
                    **data, "summary": summary, "message": summary, "isError": result.is_error,
                })
            if exited:
                yield _ToolLoopEnd(None)
                return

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

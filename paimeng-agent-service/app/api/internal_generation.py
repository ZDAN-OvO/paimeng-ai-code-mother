import asyncio
from collections.abc import AsyncIterator
from contextlib import aclosing
from datetime import UTC, datetime
from typing import Annotated, Literal, Self
from uuid import UUID

from anyio import CancelScope, create_task_group
from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse
from pydantic import (
    AfterValidator, BaseModel, ConfigDict, JsonValue, SecretStr, StrictStr, StringConstraints,
    field_validator, model_validator,
)
from starlette.types import Receive, Scope, Send

from app.agent.execution_authorizer import AuthorizationUnavailable, ExecutionAuthorizer, ExecutionRejected
from app.agent.long_term_memory import MemoryContext
from app.agent.run_registry import RunHandle, RunRegistry
from app.agent.runner import GenerationEvent, GenerationRun, GenerationRunner
from app.api.dependencies import HistoryDependency, require_internal_token
from app.api.internal_history import AppID, MessageRecord, pg_json, pg_text
from app.db.history_repository import GenerationTaskNotFound, HistoryDeleted, MessageConflict
from app.db.models import MAX_BIGINT, Attachments, GenerationStatus, ProcessRecord
from app.guardrail.input_safety import InvalidInput, validate_input
from app.history import HistoryService
from app.process_record import BUILD_RESULT_FIELDS, InvalidProcessRecord, compact_json, validate_process_record
from app.routing.type_router import CodeGenType

router = APIRouter(prefix="/internal/v1", dependencies=[Depends(require_internal_token)])
StringID = Annotated[str, StringConstraints(strict=True, pattern=r"^[1-9][0-9]{0,18}$")]
TERMINAL_EVENTS = {"completed", "failed", "cancelled"}


class GenerationBody(BaseModel):
    model_config = ConfigDict(extra="forbid")

    appId: StringID
    userId: StringID
    taskId: UUID
    codeGenType: CodeGenType
    message: StrictStr
    attachments: Attachments | None = None
    executionToken: SecretStr | None = None
    memory: MemoryContext | None = None
    workspaceMode: Literal["legacy", "direct"] = "legacy"

    @model_validator(mode="after")
    def validate_image_execution(self) -> Self:
        if self.executionToken is not None and not self.executionToken.get_secret_value().strip():
            raise ValueError("任务执行授权不能为空")
        if self.attachments and self.executionToken is None:
            raise ValueError("提供图片时必须携带任务执行授权")
        return self

    @field_validator("appId", "userId")
    @classmethod
    def validate_id(cls, value: str) -> str:
        if int(value) > MAX_BIGINT:
            raise ValueError("ID 超出范围")
        return value


class CommitBody(BaseModel):
    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)

    taskId: UUID
    status: GenerationStatus
    content: str
    buildResult: Annotated[dict[str, JsonValue], AfterValidator(pg_json)] | None
    processRecord: Annotated[ProcessRecord, AfterValidator(pg_json)] | None = None

    @field_validator("content")
    @classmethod
    def validate_content_encoding(cls, value: str) -> str:
        return pg_text(value)

    @field_validator("buildResult")
    @classmethod
    def validate_build_result(cls, value: dict | None) -> dict | None:
        if value is not None and value.keys() - BUILD_RESULT_FIELDS:
            raise ValueError("构建结果含未知字段")
        return value

    @model_validator(mode="after")
    def validate_process(self) -> Self:
        if self.processRecord is not None:
            validate_process_record(self.processRecord, self.status)
        return self


def _sse(event: GenerationEvent) -> str:
    payload = compact_json(event.data)
    return f"event: {event.type}\ndata: {payload}\n\n"


class _RunResponse(StreamingResponse):
    def __init__(
        self,
        body: GenerationBody,
        token: SecretStr,
        runner: GenerationRunner,
        history: HistoryService,
        registry: RunRegistry,
        authorizer: ExecutionAuthorizer,
    ):
        self.generation = body
        self.token = token
        self.runner = runner
        self.history = history
        self.registry = registry
        self.authorizer = authorizer
        self.terminal = False
        self.run: GenerationRun | None = None
        self.handle: RunHandle
        self.stream = self._stream()
        super().__init__(
            self.stream,
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )

    async def _prepare(self) -> GenerationRun:
        body = self.generation
        app_id = int(body.appId)
        await self.authorizer.authorize(app_id, body.taskId, self.token)
        if self.handle.cancelled.is_set():
            raise ExecutionRejected
        validate_input(body.message)
        user_message = await self.history.start_generation(
            app_id, int(body.userId), body.taskId, body.message, attachments=body.attachments,
        )
        return GenerationRun(
            app_id, body.taskId, body.codeGenType, user_message, body.attachments, self.token,
            memory=body.memory, input_message=body.message, direct=body.workspaceMode == "direct",
        )

    async def _stream(self) -> AsyncIterator[str]:
        assert self.run is not None
        async with aclosing(self.runner.events(self.run, self.history, self.handle)) as events:
            async for event in events:
                frame = _sse(event)
                self.terminal = event.type in TERMINAL_EVENTS
                yield frame
                if self.terminal:
                    return

    async def _respond(self, scope: Scope, receive: Receive, send: Send) -> None:
        try:
            self.run = await asyncio.shield(self.handle.start(self._prepare()))
        except asyncio.CancelledError:
            if not self.handle.cancelled.is_set():
                raise
            response = JSONResponse({"detail": "任务执行已取消"}, status_code=409)
        except InvalidInput as exc:
            now = datetime.now(UTC).isoformat().replace("+00:00", "Z")
            response = Response(_sse(GenerationEvent("failed", {
                "code": "INVALID_INPUT", "message": str(exc), "content": "", "buildResult": None,
                "processRecord": {
                    "version": 1, "startedAt": now, "finishedAt": now,
                    "durationMs": 0, "outcome": "failed", "items": [],
                },
            })), media_type=self.media_type, headers=self.headers)
        except ExecutionRejected:
            response = JSONResponse({"detail": "任务执行授权已失效"}, status_code=409)
        except AuthorizationUnavailable:
            response = JSONResponse({"detail": "任务执行授权暂不可用"}, status_code=503)
        except HistoryDeleted:
            response = JSONResponse({"detail": "应用历史已删除"}, status_code=410)
        except MessageConflict:
            response = JSONResponse({"detail": "此生成任务已受理"}, status_code=409)
        else:
            response = None
        try:
            if response is None:
                await self.stream_response(send)
            else:
                self.terminal = True
                await response(scope, receive, send)
        except OSError:
            # ASGI 服务器也可能通过发送失败报告断连。
            pass

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        body = self.generation
        handle = self.registry.register(body.taskId, app_id=int(body.appId) if body.workspaceMode == "direct" else None)
        if handle is None:
            await JSONResponse({"detail": "此生成任务正在执行或已取消"}, status_code=409)(scope, receive, send)
            return
        self.handle = handle
        try:
            # 登记和预检也在响应生命周期内，客户端可以在收到响应头前断开。
            async with create_task_group() as group:
                async def watch_disconnect() -> None:
                    await self.listen_for_disconnect(receive)
                    if not self.terminal:
                        handle.stop()
                    group.cancel_scope.cancel()

                # 即使模型没有后续帧可发送，也能收到 ASGI 的断连通知。
                group.start_soon(watch_disconnect)
                await self._respond(scope, receive, send)
                group.cancel_scope.cancel()
        finally:
            with CancelScope(shield=True):
                try:
                    worker = handle.worker
                    if not self.terminal and (self.run is not None or (worker is not None and not worker.done())):
                        handle.stop()
                    await self.stream.aclose()
                    await handle.wait()
                    if handle.cancelled.is_set():
                        await handle.clean_containers()
                finally:
                    self.registry.release(handle)


@router.post("/generation/runs")
async def run_generation(body: GenerationBody, request: Request, history: HistoryDependency) -> StreamingResponse:
    if body.executionToken is None:
        raise HTTPException(status_code=422, detail="生成任务需要执行授权")
    state = request.app.state
    return _RunResponse(body, body.executionToken, state.generation, history, state.runs, state.execution_authorizer)


@router.post("/generation/runs/{task_id}/cancel")
async def cancel_generation(task_id: UUID, request: Request) -> dict[str, str]:
    return {"status": await request.app.state.runs.cancel(task_id)}


@router.post("/apps/{app_id}/messages/commit-result")
async def commit_result(app_id: AppID, body: CommitBody, history: HistoryDependency) -> MessageRecord:
    try:
        message = await history.commit_generation_result(
            app_id, body.taskId, body.status, body.content, body.buildResult, body.processRecord,
        )
    except InvalidProcessRecord as exc:
        raise HTTPException(status_code=422, detail="执行过程格式错误或超出限制") from exc
    except HistoryDeleted as exc:
        raise HTTPException(status_code=410, detail="应用历史已删除") from exc
    except GenerationTaskNotFound as exc:
        raise HTTPException(status_code=404, detail="生成任务对应的用户消息不存在") from exc
    except MessageConflict as exc:
        raise HTTPException(status_code=409, detail="此任务的已提交结果不一致") from exc
    return MessageRecord.from_history(message)

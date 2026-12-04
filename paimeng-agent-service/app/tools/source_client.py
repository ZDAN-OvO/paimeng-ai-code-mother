import asyncio
import logging
from dataclasses import dataclass, field
from uuid import UUID, uuid4

import httpx
from pydantic import SecretStr

from app.config import Settings

logger = logging.getLogger(__name__)
BUILD_PENDING = frozenset({"queued", "pending", "preparing", "running"})
BUILD_FINAL = frozenset({"succeeded", "failed", "cancelled"})
SOURCE_ERRORS = {
    400: "源码请求参数无效",
    401: "源码任务授权已失效",
    403: "此任务没有源码操作权限",
    404: "当前应用中找不到指定文件、提交或构建",
    409: "源码状态发生变化或操作冲突，请重新读取后再决定",
    410: "此应用不存在或任务授权已失效",
    422: "源码操作不符合路径或内容规则",
    423: "工作区正在恢复，暂时无法执行此操作",
}


class SourceError(Exception):
    def __init__(self, message: str, status: int | None = None):
        super().__init__(message)
        self.status = status


class SourceOutcomeUnknown(SourceError):
    pass


@dataclass(frozen=True)
class SourceExecution:
    app_id: int
    task_id: UUID
    workspace_generation: int
    token: SecretStr = field(repr=False)


class SourceClient:
    def __init__(self, settings: Settings, *, transport: httpx.AsyncBaseTransport | None = None):
        self.base_url = settings.java_backend_base_url.rstrip("/")
        self.internal_token = settings.internal_api_token
        self.transport = transport

    async def _post(
        self, execution: SourceExecution, action: str, values: dict, *, accept_empty: bool = False,
    ) -> dict:
        endpoint = f"{self.base_url}/internal/v1/source/apps/{execution.app_id}/tasks/{execution.task_id}/{action}"
        headers = {
            "X-Internal-Token": self.internal_token.get_secret_value(),
            "X-Task-Execution-Token": execution.token.get_secret_value(),
        }
        try:
            async with httpx.AsyncClient(timeout=10, trust_env=False, transport=self.transport) as client:
                response = await client.post(
                    endpoint, headers=headers, json={**values, "workspaceGeneration": execution.workspace_generation},
                )
        except (httpx.HTTPError, httpx.InvalidURL):
            raise SourceError("源码服务连接中断，暂时无法确认结果") from None
        if response.is_success:
            if accept_empty:
                return {}
            try:
                result = response.json()
            except (ValueError, RecursionError):
                result = None
            if isinstance(result, dict):
                return result
            raise SourceError("源码服务返回了无效结果")
        if response.status_code in SOURCE_ERRORS:
            raise SourceError(SOURCE_ERRORS[response.status_code], response.status_code)
        raise SourceError("源码服务暂不可用")

    async def read(self, execution: SourceExecution, action: str, **values) -> dict:
        return await self._post(execution, action, values)

    async def mutate(self, execution: SourceExecution, action: str, **values) -> dict:
        operation_id = str(uuid4())
        request = {"operationId": operation_id, **values}
        for attempt in range(3):
            try:
                return await self._post(execution, action, request)
            except SourceError as exc:
                if exc.status is not None:
                    if attempt:
                        raise SourceOutcomeUnknown("原源码操作结果未确认，请等待服务端恢复本轮任务") from None
                    raise
            try:
                recorded = await self.read(execution, "operation", operation=action, operationId=operation_id)
            except SourceError as exc:
                if exc.status in (401, 403, 410):
                    raise SourceOutcomeUnknown("源码操作结果未确认，任务授权已失效") from None
            else:
                if recorded.get("status") == "discarded":
                    raise SourceError("源码操作已终止，未继续执行", status=409)
                if isinstance(result := recorded.get("result"), dict) and (
                    action != "restore" or isinstance(result.get("buildId"), str)
                ):
                    return result
            if attempt < 2:
                await asyncio.sleep(0.2 * (attempt + 1))
        raise SourceOutcomeUnknown("源码操作结果未确认，请等待服务端恢复本轮任务")

    async def wait_build(self, execution: SourceExecution, result: dict, *, history: bool = False) -> dict:
        try:
            build_id = str(UUID(result["buildId"]))
        except (KeyError, ValueError, TypeError, AttributeError):
            raise SourceOutcomeUnknown("构建服务没有返回有效的构建标识") from None
        deadline = asyncio.get_running_loop().time() + 840
        delay = 0.5
        pending = BUILD_PENDING | {"received"} if history else BUILD_PENDING
        final = BUILD_FINAL if history else BUILD_FINAL | {"received"}
        while result.get("status") in pending:
            if asyncio.get_running_loop().time() >= deadline:
                raise SourceOutcomeUnknown("等待构建结果超时，请查看本轮构建状态")
            await asyncio.sleep(delay)
            try:
                updated = await self.read(execution, "build-status", buildId=build_id)
            except SourceError as exc:
                if exc.status is not None:
                    raise SourceOutcomeUnknown(str(exc)) from None
            else:
                if updated.get("buildId") != build_id:
                    raise SourceOutcomeUnknown("构建服务返回了其他构建的结果")
                result = updated
            delay = min(delay * 2, 2)
        if result.get("status") not in final:
            raise SourceOutcomeUnknown("构建服务返回了未知构建状态")
        return result

    async def report_build(self, execution: SourceExecution, values: dict) -> bool:
        for attempt in range(3):
            try:
                await self._post(execution, "build-result", values, accept_empty=True)
            except SourceError as exc:
                if exc.status is not None:
                    logger.warning("构建回调被拒绝，buildId=%s，status=%s", values["buildId"], exc.status)
                    return True
                if attempt < 2:
                    await asyncio.sleep(0.5 * (attempt + 1))
            else:
                return True
        logger.error("构建回调未确认，buildId=%s", values["buildId"])
        return False

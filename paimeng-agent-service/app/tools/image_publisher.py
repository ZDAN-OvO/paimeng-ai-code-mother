from dataclasses import dataclass
from uuid import UUID

import httpx
from pydantic import BaseModel, ConfigDict, SecretStr, ValidationError

from app.config import Settings
from app.db.models import ImageID
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.workspace_tools import ToolResult


class ImageCallbackError(RuntimeError):
    pass


@dataclass(frozen=True)
class ImageExecution:
    app_id: int
    task_id: UUID
    token: SecretStr


class _PublishArguments(BaseModel):
    model_config = ConfigDict(extra="forbid")

    imageId: ImageID


PUBLISH_IMAGE_SCHEMA = {
    "type": "function",
    "name": "publishImage",
    "description": "按图片 ID 为当前应用的用户图片预留公开素材地址，支持本轮和历史图片。地址在成功交付时生效。",
    "parameters": _PublishArguments.model_json_schema(),
}


def _http_url(value: object) -> bool:
    if not isinstance(value, str) or not value.isascii() or any(not 33 <= ord(char) <= 126 for char in value):
        return False
    try:
        url = httpx.URL(value)
        return url.scheme in {"http", "https"} and bool(url.host) and not url.userinfo and not url.fragment
    except (ValueError, httpx.InvalidURL):
        return False


class ImageAttachmentClient:
    def __init__(self, settings: Settings, *, transport: httpx.AsyncBaseTransport | None = None):
        self.base_url = settings.java_backend_base_url.rstrip("/")
        self.internal_token = settings.internal_api_token
        self.transport = transport

    async def _post(self, execution: ImageExecution, action: str, **payload) -> dict:
        endpoint = (
            f"{self.base_url}/internal/v1/apps/{execution.app_id}/tasks/{execution.task_id}"
            f"/image-attachments/{action}"
        )
        try:
            async with httpx.AsyncClient(timeout=10, trust_env=False, transport=self.transport) as client:
                response = await client.post(
                    endpoint,
                    headers={"X-Internal-Token": self.internal_token.get_secret_value()},
                    json={"executionToken": execution.token.get_secret_value(), **payload},
                )
                response.raise_for_status()
                data = response.json()
                if isinstance(data, dict):
                    return data
        except (httpx.HTTPError, httpx.InvalidURL, ValueError, RecursionError):
            pass
        raise ImageCallbackError("图片服务暂不可用或任务执行授权已失效")

    async def sign(self, execution: ImageExecution, image_ids: list[str]) -> list[str]:
        data = await self._post(execution, "sign", imageIds=image_ids)
        rows = data.get("images")
        result = {}
        if isinstance(rows, list):
            for row in rows:
                if not isinstance(row, dict):
                    break
                image_id, url = row.get("id"), row.get("inputImageUrl")
                if not isinstance(image_id, str) or image_id not in image_ids or image_id in result or not _http_url(url):
                    break
                result[image_id] = url
            else:
                if len(result) == len(image_ids):
                    return [result[image_id] for image_id in image_ids]
        raise ImageCallbackError("图片服务返回的签名与本轮附件不一致")

    async def publish(self, execution: ImageExecution, raw_arguments: str, urls: SensitiveURLs) -> ToolResult:
        try:
            arguments = _PublishArguments.model_validate_json(raw_arguments)
        except ValidationError:
            return ToolResult("请提供字符串格式的图片 ID", "图片 ID 格式无效", is_error=True)
        try:
            data = await self._post(execution, f"{arguments.imageId}/reserve-public")
            url = data.get("publicUrl")
            if not _http_url(url) or urls.contains(url):
                raise ImageCallbackError("图片服务返回了无效的公开素材地址")
        except ImageCallbackError:
            message = "无法预留图片素材，请确认图片属于当前应用且任务仍可执行"
            return ToolResult(message, message, is_error=True)
        return ToolResult(
            f"公开素材地址：{url}\n"
            "此地址在任务成功交付且网页引用该图片后生效。以单一完整字面量写入图片属性，"
            "不要拼接、拆分，也不要在构建时请求这个地址。",
            "已预留交付用图片地址",
        )

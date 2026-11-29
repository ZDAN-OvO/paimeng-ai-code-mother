import json
from typing import Protocol

from app.tools.image_publisher import PUBLISH_IMAGE_SCHEMA, ImageAttachmentClient, ImageExecution
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.workspace_tools import ToolResult, WorkspaceTools


class AsyncTools(Protocol):
    def schemas(self) -> list[dict]: ...

    async def call(self, name: str, raw_arguments: str, *, sensitive_urls: SensitiveURLs) -> ToolResult: ...


class ToolDispatcher:
    def __init__(
        self, workspace: WorkspaceTools, external: AsyncTools, urls: SensitiveURLs,
        image_client: ImageAttachmentClient | None, image_execution: ImageExecution | None,
    ):
        self.workspace = workspace
        self.external = external
        self.urls = urls
        self.image_client = image_client
        self.image_execution = image_execution
        self.external_schemas = external.schemas()
        self.external_names = {schema["name"] for schema in self.external_schemas}

    def schemas(self) -> list[dict]:
        schemas = [*self.workspace.schemas(), *self.external_schemas]
        if self.image_client is not None and self.image_execution is not None:
            schemas.append(PUBLISH_IMAGE_SCHEMA)
        return schemas

    def blocked(self, raw_arguments: str) -> bool:
        if self.urls.contains(raw_arguments):
            return True
        try:
            arguments = json.loads(raw_arguments)
        except (ValueError, RecursionError):
            return False
        return self.urls.contains_json(arguments)

    async def call(self, name: str, raw_arguments: str) -> ToolResult:
        if self.blocked(raw_arguments):
            message = "工具参数含私有图片地址，请用图片 ID 调用 publishImage 获取素材地址"
            return ToolResult(message, message, is_error=True)
        if name == "publishImage" and self.image_client is not None and self.image_execution is not None:
            return await self.image_client.publish(self.image_execution, raw_arguments, self.urls)
        if name in self.external_names:
            return await self.external.call(name, raw_arguments, sensitive_urls=self.urls)
        return self.workspace.call(name, raw_arguments)

import json
from typing import Protocol

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from app.tools.image_publisher import PUBLISH_IMAGE_SCHEMA, ImageAttachmentClient, ImageExecution
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.source_tools import TREE_MUTATIONS, SourceTools
from app.tools.workspace_tools import MUTATION_TOOLS, ToolResult, WorkspaceTools


class AsyncTools(Protocol):
    def schemas(self) -> list[dict]: ...

    async def call(self, name: str, raw_arguments: str, *, sensitive_urls: SensitiveURLs) -> ToolResult: ...


class _ExitArguments(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    chatOnly: bool = Field(default=False, description="只需聊天、查看或管理记忆、或确认范围时设为 true。")


_CHAT_EXIT = {
    "type": "function",
    "name": "exit",
    "description": "结束工具调用，准备输出最终结果。",
    "parameters": _ExitArguments.model_json_schema(),
}


class ToolDispatcher:
    def __init__(
        self, workspace: WorkspaceTools | SourceTools, external: AsyncTools, urls: SensitiveURLs,
        image_client: ImageAttachmentClient | None, image_execution: ImageExecution | None,
        *, allow_chat_only: bool = False,
    ):
        self.workspace = workspace
        self.source = workspace if isinstance(workspace, SourceTools) else None
        self.external = external
        self.urls = urls
        self.image_client = image_client
        self.image_execution = image_execution
        self.external_schemas = external.schemas()
        self.external_names = {schema["name"] for schema in self.external_schemas}
        self.allow_chat_only = allow_chat_only
        self.requested_chat_only = False
        self.started_site_work = False

    def schemas(self) -> list[dict]:
        schemas = [*self.workspace.schemas(), *self.external_schemas]
        if self.allow_chat_only:
            schemas = [_CHAT_EXIT if schema["name"] == "exit" else schema for schema in schemas]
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
        changes_site = name in MUTATION_TOOLS or name == "publishImage" or self.source is not None and name in TREE_MUTATIONS
        if changes_site and self.source is None:
            self.started_site_work = True
        if self.blocked(raw_arguments):
            message = "工具参数含私有图片地址，请用图片 ID 调用 publishImage 获取素材地址"
            return ToolResult(message, message, is_error=True)
        if self.allow_chat_only and name == "exit":
            try:
                self.requested_chat_only = _ExitArguments.model_validate_json(raw_arguments).chatOnly
            except ValidationError:
                message = "结束工具的参数格式错误"
                return ToolResult(message, message, is_error=True)
            if self.source is not None:
                return await self.source.call(name, "{}")
            return self.workspace.call(name, "{}")
        if name == "publishImage" and self.image_client is not None and self.image_execution is not None:
            result = await self.image_client.publish(self.image_execution, raw_arguments, self.urls)
            if not result.is_error:
                self.started_site_work = True
            return result
        if name in self.external_names:
            return await self.external.call(name, raw_arguments, sensitive_urls=self.urls)
        if self.source is not None:
            result = await self.source.call(name, raw_arguments)
            if changes_site and not result.is_error:
                self.started_site_work = True
            return result
        return self.workspace.call(name, raw_arguments)

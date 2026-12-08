from uuid import UUID, uuid4

import httpx

from app.config import Settings
from app.tools.image_publisher import ImageExecution
from app.tools.workspace_paths import WorkspaceError


class WorkspaceCallbacks:
    def __init__(self, settings: Settings):
        self.base_url = settings.java_backend_base_url.rstrip("/")
        self.internal_token = settings.internal_api_token
        self.transport: httpx.AsyncBaseTransport | None = None

    async def _post(self, execution: ImageExecution, action: str, **fields: str | None) -> httpx.Response:
        endpoint = f"{self.base_url}/internal/v1/apps/{execution.app_id}/tasks/{execution.task_id}/workspace/{action}"
        try:
            async with httpx.AsyncClient(timeout=httpx.Timeout(30.0, connect=2.0), trust_env=False, transport=self.transport) as client:
                return await client.post(
                    endpoint, headers={"X-Internal-Token": self.internal_token.get_secret_value()},
                    json={"executionToken": execution.token.get_secret_value(), **fields},
                )
        except (httpx.HTTPError, httpx.InvalidURL):
            raise WorkspaceError("工作区授权服务暂不可用") from None

    async def start(self, execution: ImageExecution) -> UUID:
        build = uuid4()
        if (await self._post(execution, "validation/start", buildId=str(build))).status_code != 204:
            raise WorkspaceError("服务未确认旧验证凭据失效")
        return build

    async def complete(self, execution: ImageExecution, build: UUID, tree: str, digest: str | None) -> None:
        response = await self._post(
            execution, "validation/complete", buildId=str(build), treeOid=tree, artifactDigest=digest,
        )
        if response.status_code != 204:
            raise WorkspaceError("验证凭据未获确认，请重新验证当前版本")

    async def preflight(self, execution: ImageExecution) -> None:
        response = await self._post(execution, "assets/preflight")
        if response.status_code == 204:
            return
        if response.status_code == 409:
            try:
                payload = response.json()
            except ValueError:
                payload = None
            message = payload.get("message") if isinstance(payload, dict) else None
            if isinstance(message, str) and message.strip():
                for secret in (execution.token, self.internal_token):
                    message = message.replace(secret.get_secret_value(), "[已隐藏]")
                raise WorkspaceError(message[:600])
            raise WorkspaceError("预检发现尚未公开的图片，请重新预留或移除引用")
        raise WorkspaceError("无法预检应用素材")

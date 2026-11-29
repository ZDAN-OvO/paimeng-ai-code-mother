from uuid import UUID

import httpx
from pydantic import SecretStr

from app.config import Settings


class ExecutionRejected(Exception):
    pass


class AuthorizationUnavailable(Exception):
    pass


class ExecutionAuthorizer:
    def __init__(self, settings: Settings, *, transport: httpx.AsyncBaseTransport | None = None):
        self.base_url = settings.java_backend_base_url.rstrip("/")
        self.internal_token = settings.internal_api_token
        self.transport = transport

    async def authorize(self, app_id: int, task_id: UUID, token: SecretStr) -> None:
        endpoint = f"{self.base_url}/internal/v1/apps/{app_id}/tasks/{task_id}/authorize-execution"
        try:
            async with httpx.AsyncClient(timeout=3, trust_env=False, transport=self.transport) as client:
                response = await client.post(
                    endpoint, headers={"X-Internal-Token": self.internal_token.get_secret_value()},
                    json={"executionToken": token.get_secret_value()},
                )
        except (httpx.HTTPError, httpx.InvalidURL):
            raise AuthorizationUnavailable from None
        if response.status_code == 204:
            return
        if response.status_code in (400, 401, 403, 404, 409, 410):
            raise ExecutionRejected
        raise AuthorizationUnavailable

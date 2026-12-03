from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from redis.asyncio import Redis
from redis.asyncio.retry import Retry
from redis.backoff import NoBackoff

from app.agent.execution_authorizer import ExecutionAuthorizer
from app.agent.responses import ResponsesModel
from app.agent.run_registry import RunRegistry
from app.agent.runner import GenerationRunner
from app.api import internal_builds, internal_generation, internal_history, internal_routing
from app.builder.fixed_build import FixedBuilds
from app.config import Settings
from app.db.connection import create_engine
from app.db.history_repository import HistoryRepository
from app.history import HistoryService
from app.memory.versioned_redis_memory import VersionedRedisMemory
from app.model import build_responses_model
from app.routing.type_router import TypeRouter
from app.tools.external_tools import ExternalTools
from app.tools.image_publisher import ImageAttachmentClient
from app.tools.sensitive_urls import SensitiveURLs
from app.tools.source_client import SourceClient


def create_app(settings: Settings | None = None) -> FastAPI:
    @asynccontextmanager
    async def lifespan(application: FastAPI):
        config = settings or Settings()
        application.state.settings = config
        model = build_responses_model(config)
        application.state.type_router = TypeRouter(model)
        application.state.runs = RunRegistry()
        source_client = SourceClient(config)
        application.state.source_builds = FixedBuilds(config, source_client)
        application.state.execution_authorizer = ExecutionAuthorizer(config)
        application.state.generation = GenerationRunner(
            ResponsesModel(model),
            config.paimeng_workspace_root,
            config.generation_context_tokens,
            ExternalTools(config),
            max_tool_calls=config.max_tool_calls,
            private_image_bucket=config.cos_private_client_bucket,
            image_client=ImageAttachmentClient(config),
            source_client=source_client,
        )
        engine = create_engine(config.postgres_url)
        try:
            async with Redis.from_url(
                config.memory_redis_url,
                decode_responses=True,
                socket_connect_timeout=0.5,
                socket_timeout=0.5,
                retry=Retry(NoBackoff(), 0),
            ) as redis:
                application.state.history = HistoryService(
                    HistoryRepository(engine), VersionedRedisMemory(redis),
                    sensitive_urls=SensitiveURLs(config.cos_private_client_bucket),
                )
                yield
        finally:
            await application.state.source_builds.close()
            await engine.dispose()

    application = FastAPI(title="Paimeng Agent Service", lifespan=lifespan)
    application.include_router(internal_history.router)
    application.include_router(internal_routing.router)
    application.include_router(internal_generation.router)
    application.include_router(internal_builds.router)

    @application.exception_handler(RequestValidationError)
    async def invalid_request(_request, _exc) -> JSONResponse:
        # 默认错误正文会把被拒绝的字段原文和字段名返回给调用方。
        return JSONResponse(status_code=422, content={"detail": "请求参数格式错误"})

    @application.get("/health")
    async def health() -> dict[str, str]:
        return {"status": "ok"}

    return application


app = create_app()

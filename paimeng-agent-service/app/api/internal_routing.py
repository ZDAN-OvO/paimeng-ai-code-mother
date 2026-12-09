import logging

from fastapi import APIRouter, Depends, HTTPException
from openai import APIError
from pydantic import BaseModel, StrictStr

from app.api.dependencies import RouterDependency, require_internal_token
from app.guardrail.input_safety import InvalidInput, validate_input
from app.routing.type_router import CodeGenType, InvalidRouteOutput

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/internal/v1", dependencies=[Depends(require_internal_token)])


class RouteRequest(BaseModel):
    initPrompt: StrictStr


class RouteResponse(BaseModel):
    codeGenType: CodeGenType


@router.post("/routing/code-gen-type")
async def route_code_gen_type(body: RouteRequest, type_router: RouterDependency) -> RouteResponse:
    try:
        validate_input(body.initPrompt)
    except InvalidInput as exc:
        raise HTTPException(status_code=422, detail={"code": "INVALID_INPUT"}) from exc
    try:
        return RouteResponse(codeGenType=await type_router.route(body.initPrompt))
    except InvalidRouteOutput as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    except (APIError, ValueError) as exc:
        logger.warning("路由模型请求失败，错误类型=%s", type(exc).__name__)
        raise HTTPException(status_code=502, detail="路由模型暂不可用") from exc

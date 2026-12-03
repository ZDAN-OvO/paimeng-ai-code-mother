from uuid import UUID

from fastapi import APIRouter, Depends, HTTPException, Request, Response

from app.api.dependencies import require_internal_token
from app.builder.fixed_build import BuildRequest

router = APIRouter(prefix="/internal/v1/generation/builds", dependencies=[Depends(require_internal_token)])


@router.post("", status_code=202)
async def launch_build(body: BuildRequest, request: Request) -> Response:
    if not request.app.state.source_builds.launch(body):
        raise HTTPException(status_code=409, detail="构建标识或目录已被占用，或构建已取消")
    return Response(status_code=202)


@router.post("/{build_id}/cancel")
async def cancel_build(build_id: UUID, request: Request) -> dict[str, str]:
    return {"status": await request.app.state.source_builds.cancel(build_id)}

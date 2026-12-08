from typing import Literal

from fastapi import APIRouter, Depends
from pydantic import BaseModel, ConfigDict, StrictStr

from app.api.dependencies import require_internal_token
from app.guardrail.input_safety import InputRejectionCode, InvalidInput, validate_input

router = APIRouter(prefix="/internal/v1", dependencies=[Depends(require_internal_token)])


class InputRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    message: StrictStr


class ValidInput(BaseModel):
    valid: Literal[True] = True


class RejectedInput(BaseModel):
    valid: Literal[False] = False
    code: InputRejectionCode


@router.post("/input/validate")
async def preflight_input(body: InputRequest) -> ValidInput | RejectedInput:
    try:
        validate_input(body.message)
    except InvalidInput as exc:
        return RejectedInput(code=exc.code)
    return ValidInput()

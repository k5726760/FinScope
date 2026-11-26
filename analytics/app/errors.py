"""공통 에러 응답 (API.md §7.1, AGENTS §7). 코드는 SPEC §6 표에 있는 것만 쓴다.

형식: {"code", "message", "timestamp", "trace_id", "errors": [{"field", "reason"}]}
- FastAPI 기본 검증 에러(422 + detail)는 400 INVALID_REQUEST로 바꾼다.
  우리 계약의 422는 데이터 부족(INSUFFICIENT_TRANSACTION_DATA)뿐이다.
- 500에는 내부 예외 메시지·스택 트레이스를 넣지 않는다.
- timestamp는 응답 메타데이터라서 현재 KST 시각을 쓴다 (P4 결정 A6).
  분석 계산에는 시계를 쓰지 않는다.
"""

import uuid
from datetime import UTC, datetime, timedelta, timezone

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict
from starlette.exceptions import HTTPException as StarletteHTTPException

# 한국은 일광 절약 시간이 없어 고정 오프셋으로 충분하다 (Windows에 tzdata가 없어도 동작).
KST = timezone(timedelta(hours=9), "KST")
REQUEST_ID_HEADER = "X-Request-Id"
_MAX_REQUEST_ID_LENGTH = 100

INTERNAL_ERROR_MESSAGE = "서버 내부 오류가 발생했습니다."


class FieldError(BaseModel):
    model_config = ConfigDict(extra="forbid")

    field: str
    reason: str


class ErrorResponse(BaseModel):
    model_config = ConfigDict(extra="forbid")

    code: str
    message: str
    timestamp: str
    trace_id: str
    errors: list[FieldError]


class AnalyticsError(Exception):
    """업무·인증 오류. 핸들러가 공통 형식으로 바꾼다."""

    def __init__(self, status_code: int, code: str, message: str) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.code = code
        self.message = message


class InsufficientTransactionDataError(AnalyticsError):
    def __init__(self, message: str) -> None:
        super().__init__(422, "INSUFFICIENT_TRANSACTION_DATA", message)


def resolve_trace_id(header_value: str | None) -> str:
    """X-Request-Id가 있으면 그 값, 없거나 비정상이면 새로 만든다 (AGENTS §6, §7)."""
    if (
        header_value
        and len(header_value) <= _MAX_REQUEST_ID_LENGTH
        and header_value.isascii()
        and header_value.isprintable()
    ):
        return header_value
    return str(uuid.uuid4())


def trace_id_of(request: Request) -> str:
    trace_id = getattr(request.state, "trace_id", None)
    if isinstance(trace_id, str):
        return trace_id
    return resolve_trace_id(request.headers.get(REQUEST_ID_HEADER))


def now_kst_iso() -> str:
    return datetime.now(UTC).astimezone(KST).isoformat(timespec="seconds")


def error_response(
    status_code: int,
    code: str,
    message: str,
    trace_id: str,
    errors: list[FieldError] | None = None,
) -> JSONResponse:
    body = ErrorResponse(
        code=code,
        message=message,
        timestamp=now_kst_iso(),
        trace_id=trace_id,
        errors=errors or [],
    )
    return JSONResponse(
        status_code=status_code,
        content=body.model_dump(),
        headers={REQUEST_ID_HEADER: trace_id},
    )


def _field_name(location: tuple[object, ...]) -> str:
    # ("body", "targets", 0, "amount_krw") → "targets.0.amount_krw"
    parts = [str(part) for part in location if part != "body"]
    return ".".join(parts) if parts else "request"


async def _handle_validation(request: Request, exc: Exception) -> JSONResponse:
    assert isinstance(exc, RequestValidationError)
    # 입력값(input)은 응답에 넣지 않는다. 거래 description 원문이 들어갈 수 있다 (AGENTS §5).
    errors = [
        FieldError(field=_field_name(tuple(err.get("loc", ()))), reason=str(err.get("msg", "")))
        for err in exc.errors()
    ]
    return error_response(
        400, "INVALID_REQUEST", "요청이 내부 API 계약과 다릅니다.", trace_id_of(request), errors
    )


async def _handle_analytics_error(request: Request, exc: Exception) -> JSONResponse:
    assert isinstance(exc, AnalyticsError)
    return error_response(exc.status_code, exc.code, exc.message, trace_id_of(request))


async def _handle_http_error(request: Request, exc: Exception) -> JSONResponse:
    assert isinstance(exc, StarletteHTTPException)
    if exc.status_code == 404:
        code, message = "RESOURCE_NOT_FOUND", "요청한 경로가 없습니다."
    elif exc.status_code == 401:
        code, message = "UNAUTHORIZED", "내부 인증에 실패했습니다."
    elif exc.status_code >= 500:
        code, message = "INTERNAL_ERROR", INTERNAL_ERROR_MESSAGE
    else:
        code, message = "INVALID_REQUEST", "요청이 내부 API 계약과 다릅니다."
    return error_response(exc.status_code, code, message, trace_id_of(request))


async def _handle_unexpected(request: Request, exc: Exception) -> JSONResponse:
    return error_response(500, "INTERNAL_ERROR", INTERNAL_ERROR_MESSAGE, trace_id_of(request))


def register_error_handlers(app: FastAPI) -> None:
    app.add_exception_handler(RequestValidationError, _handle_validation)
    app.add_exception_handler(AnalyticsError, _handle_analytics_error)
    app.add_exception_handler(StarletteHTTPException, _handle_http_error)
    app.add_exception_handler(Exception, _handle_unexpected)

"""OpenAPI(Swagger) 오류 응답 문서 (API.md §7.1). 실제 동작은 바꾸지 않고 문서만 맞춘다.

- 오류 본문은 공통 `ErrorResponse` 스키마 하나만 참조한다.
- FastAPI는 본문이 있는 엔드포인트에 기본 422 "Validation Error"(`HTTPValidationError`)를 붙인다.
  이 프로젝트는 그 검증 오류를 400 INVALID_REQUEST로 바꾸므로(app.errors) 기본 422는 실제로
  나오지 않는다. 문서에서 지우고, 422는 업무 오류(INSUFFICIENT_TRANSACTION_DATA)가 나는
  예측 엔드포인트에만 적는다.
- 예시 값은 가짜다(토큰·개인정보 없음).
"""

from typing import Any

from fastapi import FastAPI
from fastapi.openapi.utils import get_openapi

from app.errors import INTERNAL_ERROR_MESSAGE, ErrorResponse

_EXAMPLE_TRACE_ID = "c0a8012e-7f3d-4b8e-9b1a-2f6d1e0c9a11"
_EXAMPLE_TIMESTAMP = "2026-11-26T15:31:00+09:00"


def _error(
    status_description: str, code: str, message: str, errors: list[dict[str, str]]
) -> dict[str, Any]:
    return {
        "model": ErrorResponse,
        "description": status_description,
        "content": {
            "application/json": {
                "example": {
                    "code": code,
                    "message": message,
                    "timestamp": _EXAMPLE_TIMESTAMP,
                    "trace_id": _EXAMPLE_TRACE_ID,
                    "errors": errors,
                }
            }
        },
    }


_COMMON: dict[int | str, dict[str, Any]] = {
    400: _error(
        "INVALID_REQUEST — 요청이 계약과 다름(타입·범위·모르는 필드·건수 한도·정합성)",
        "INVALID_REQUEST",
        "요청이 내부 API 계약과 다릅니다.",
        [{"field": "targets.0.amount_krw", "reason": "Input should be a valid integer"}],
    ),
    401: _error(
        "UNAUTHORIZED — X-Internal-Token 누락 또는 불일치",
        "UNAUTHORIZED",
        "내부 인증에 실패했습니다.",
        [],
    ),
    500: _error(
        "INTERNAL_ERROR — 예상하지 못한 오류(내부 정보는 담지 않음)",
        "INTERNAL_ERROR",
        INTERNAL_ERROR_MESSAGE,
        [],
    ),
}

ERROR_RESPONSES: dict[int | str, dict[str, Any]] = dict(_COMMON)

FORECAST_ERROR_RESPONSES: dict[int | str, dict[str, Any]] = {
    **_COMMON,
    422: _error(
        "INSUFFICIENT_TRANSACTION_DATA — 관측 일수 30일 미만(업무 오류, 입력 검증 오류 아님)",
        "INSUFFICIENT_TRANSACTION_DATA",
        "observed_days 29 < 30",
        [],
    ),
}

_DEFAULT_VALIDATION_SCHEMAS = ("HTTPValidationError", "ValidationError")


def install_openapi(app: FastAPI) -> None:
    """기본 422 문서를 지운 OpenAPI 스키마를 쓰도록 한다."""

    def custom_openapi() -> dict[str, Any]:
        if app.openapi_schema:
            return app.openapi_schema
        schema = get_openapi(title=app.title, version=app.version, routes=app.routes)
        ref = "#/components/schemas/HTTPValidationError"
        for operations in schema.get("paths", {}).values():
            for operation in operations.values():
                responses = operation.get("responses", {})
                default_422 = responses.get("422", {})
                body = default_422.get("content", {}).get("application/json", {})
                if body.get("schema", {}).get("$ref") == ref:
                    del responses["422"]
        components = schema.get("components", {}).get("schemas", {})
        for name in _DEFAULT_VALIDATION_SCHEMAS:
            components.pop(name, None)
        app.openapi_schema = schema
        return schema

    app.openapi = custom_openapi  # type: ignore[method-assign]

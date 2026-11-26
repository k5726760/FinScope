"""OpenAPI 오류 응답 문서 (API.md §7.1). Swagger가 실제 오류 응답을 Undocumented로 보이지 않게 한다.

실제 동작(상태 코드·오류 코드·본문)은 test_foundation·test_contract가 검증한다.
여기서는 문서가 그 동작과 같은지만 본다.
"""

from typing import Any

import pytest
from fastapi.testclient import TestClient

from app.main import app

ERROR_REF = "#/components/schemas/ErrorResponse"
schema: dict[str, Any] = TestClient(app).get("/openapi.json").json()


def responses(path: str, method: str = "post") -> dict[str, Any]:
    result: dict[str, Any] = schema["paths"][path][method]["responses"]
    return result


@pytest.mark.parametrize(
    ("path", "expected"),
    [
        ("/internal/v1/classifications", {"200", "400", "401", "500"}),
        ("/internal/v1/anomaly-detections", {"200", "400", "401", "500"}),
        ("/internal/v1/forecasts", {"200", "400", "401", "422", "500"}),
    ],
)
def test_analysis_endpoints_document_only_errors_they_can_return(
    path: str, expected: set[str]
) -> None:
    documented = responses(path)
    assert set(documented) == expected
    for status in expected - {"200"}:
        content = documented[status]["content"]["application/json"]
        assert content["schema"] == {"$ref": ERROR_REF}


@pytest.mark.parametrize(
    ("path", "status", "code"),
    [
        ("/internal/v1/classifications", "400", "INVALID_REQUEST"),
        ("/internal/v1/classifications", "401", "UNAUTHORIZED"),
        ("/internal/v1/classifications", "500", "INTERNAL_ERROR"),
        ("/internal/v1/forecasts", "422", "INSUFFICIENT_TRANSACTION_DATA"),
    ],
)
def test_error_examples_use_project_codes_and_common_shape(
    path: str, status: str, code: str
) -> None:
    example = responses(path)[status]["content"]["application/json"]["example"]
    assert set(example) == {"code", "message", "timestamp", "trace_id", "errors"}
    assert example["code"] == code
    assert example["timestamp"].endswith("+09:00")


def test_examples_match_actual_messages() -> None:
    examples = {
        status: responses("/internal/v1/forecasts")[status]["content"]["application/json"][
            "example"
        ]
        for status in ("400", "401", "422", "500")
    }
    assert examples["400"]["message"] == "요청이 내부 API 계약과 다릅니다."
    assert examples["401"]["message"] == "내부 인증에 실패했습니다."
    assert examples["422"]["message"] == "observed_days 29 < 30"
    assert examples["500"]["message"] == "서버 내부 오류가 발생했습니다."


def test_error_response_schema_matches_common_format() -> None:
    components = schema["components"]["schemas"]
    error = components["ErrorResponse"]
    assert set(error["properties"]) == {"code", "message", "timestamp", "trace_id", "errors"}
    assert set(error["required"]) == {"code", "message", "timestamp", "trace_id", "errors"}
    assert set(components["FieldError"]["properties"]) == {"field", "reason"}


def test_fastapi_default_validation_422_is_not_documented() -> None:
    # 기본 검증 오류는 400으로 바뀌므로 문서에 남기지 않는다. 업무 422와 혼동하지 않는다.
    components = schema["components"]["schemas"]
    assert "HTTPValidationError" not in components
    assert "ValidationError" not in components
    assert "422" not in responses("/internal/v1/classifications")
    assert "422" not in responses("/internal/v1/anomaly-detections")


def test_health_documents_success_only() -> None:
    assert set(responses("/internal/v1/health", "get")) == {"200"}

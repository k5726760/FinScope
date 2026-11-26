"""단계 2 내부 API 계약 (API.md §7, §8.2).

- fixtures/api_examples/*.json은 API.md §7의 JSON 예시를 원문 그대로 옮긴 것이다.
- 분류 예시는 입력이 완전해서 결과 값까지 비교한다.
- 예측·이상 판정 예시는 D1 일부만 적은 축약 예시라서 여기서는 구조만 검증한다.
  예시의 실제 수치(2,839,248원, z 5.746 등)는 D1이 필요해 미검증으로 남긴다 (G5).
"""

import copy
import json
import re
from pathlib import Path
from typing import Any

import pytest
from fastapi.testclient import TestClient
from pydantic import BaseModel

from app.errors import ErrorResponse
from app.main import app
from app.schemas.anomaly import AnomalyDetectionRequest, AnomalyDetectionResponse
from app.schemas.classification import ClassificationRequest, ClassificationResponse
from app.schemas.forecast import ForecastRequest, ForecastResponse
from tests.conftest import AUTH_HEADERS

EXAMPLES = Path(__file__).parent / "fixtures" / "api_examples"
client = TestClient(app)
SNAKE_CASE = re.compile(r"^[a-z][a-z0-9_]*$")


def load(name: str) -> dict[str, Any]:
    data: dict[str, Any] = json.loads((EXAMPLES / f"{name}.json").read_text("utf-8"))
    return data


def post(path: str, body: Any) -> Any:
    return client.post(f"/internal/v1/{path}", json=body, headers=AUTH_HEADERS)


def keys_recursive(value: Any) -> set[str]:
    if isinstance(value, dict):
        return set(value) | {k for v in value.values() for k in keys_recursive(v)}
    if isinstance(value, list):
        return {k for v in value for k in keys_recursive(v)}
    return set()


def structure(value: Any) -> Any:
    """값 대신 키 구조만 남긴다 (축약 예시의 구조 비교용)."""
    if isinstance(value, dict):
        return {k: structure(v) for k, v in sorted(value.items())}
    if isinstance(value, list):
        return [structure(value[0])] if value else []
    return type(value).__name__


# ----- 예시 JSON 원문 파싱 (extra="forbid") -----


@pytest.mark.parametrize(
    ("name", "model"),
    [
        ("classification_request", ClassificationRequest),
        ("classification_response", ClassificationResponse),
        ("forecast_request", ForecastRequest),
        ("forecast_response", ForecastResponse),
        ("anomaly_request", AnomalyDetectionRequest),
        ("anomaly_response", AnomalyDetectionResponse),
        ("error", ErrorResponse),
    ],
)
def test_api_example_json_parses(name: str, model: type[BaseModel]) -> None:
    raw = (EXAMPLES / f"{name}.json").read_text("utf-8")
    model.model_validate_json(raw)
    model.model_validate(json.loads(raw))


# ----- 엔드포인트 응답 -----


def test_classification_example_returns_the_documented_response() -> None:
    response = post("classifications", load("classification_request"))

    assert response.status_code == 200
    assert response.json() == load("classification_response")


def test_forecast_example_matches_documented_structure() -> None:
    response = post("forecasts", load("forecast_request"))

    assert response.status_code == 200
    body = response.json()
    assert structure(body) == structure(load("forecast_response"))
    # 받은 버전·기준일은 그대로 돌려준다 (AGENTS §1.2)
    assert (body["ledger_version"], body["analysis_version"], body["profile_version"]) == (42, 7, 3)
    assert (body["as_of_date"], body["target_month"]) == ("2019-10-01", "2019-10")
    ForecastResponse.model_validate(body)


def test_anomaly_example_matches_documented_structure() -> None:
    response = post("anomaly-detections", load("anomaly_request"))

    assert response.status_code == 200
    body = response.json()
    assert set(body) == set(load("anomaly_response"))
    assert set(body["results"][0]) == set(load("anomaly_response")["results"][0])
    assert body["ledger_version"] == 42
    # 예시는 기준 분포 1건만 적은 축약본이라 표본 부족으로 판정 불가가 맞다.
    assert body["results"][0]["anomaly_reason"] == "INSUFFICIENT_SAMPLES"
    assert body["results"][0]["anomaly_score"] is None


@pytest.mark.parametrize(
    ("path", "name"),
    [
        ("classifications", "classification_request"),
        ("forecasts", "forecast_request"),
        ("anomaly-detections", "anomaly_request"),
    ],
)
def test_response_fields_are_snake_case(path: str, name: str) -> None:
    body = post(path, load(name)).json()
    assert all(SNAKE_CASE.match(key) for key in keys_recursive(body))


def test_health_is_not_listed_with_auth_but_analysis_endpoints_are() -> None:
    schema = client.get("/openapi.json").json()
    analysis = schema["paths"]["/internal/v1/forecasts"]["post"]
    assert analysis["security"] == [{"APIKeyHeader": []}]
    assert "security" not in schema["paths"]["/internal/v1/health"]["get"]


# ----- 입력 검증 → 400 INVALID_REQUEST -----


def mutate(name: str, path: list[str | int], value: Any) -> dict[str, Any]:
    body = copy.deepcopy(load(name))
    target: Any = body
    for key in path[:-1]:
        target = target[key]
    target[path[-1]] = value
    return body


def remove(name: str, path: list[str | int]) -> dict[str, Any]:
    body = copy.deepcopy(load(name))
    target: Any = body
    for key in path[:-1]:
        target = target[key]
    del target[path[-1]]
    return body


def assert_invalid(path: str, body: Any, field: str | None = None) -> None:
    response = post(path, body)
    assert response.status_code == 400, response.text
    payload = response.json()
    assert payload["code"] == "INVALID_REQUEST"
    assert payload["errors"]
    if field is not None:
        assert any(err["field"].startswith(field) for err in payload["errors"]), payload["errors"]


@pytest.mark.parametrize(
    ("value", "reason"),
    [
        (14378.0, "float"),
        ("14378", "string"),
        (True, "bool"),
        (0, "below minimum 1"),
        (1_000_000_000_000, "above maximum 999,999,999,999"),
    ],
)
def test_amount_must_be_strict_integer_in_range(value: Any, reason: str) -> None:
    body = mutate("classification_request", ["targets", 0, "amount_krw"], value)
    assert_invalid("classifications", body, "targets.0.amount_krw")


def test_amount_bounds_are_inclusive() -> None:
    for value in (1, 999_999_999_999):
        body = mutate("classification_request", ["targets", 0, "amount_krw"], value)
        assert post("classifications", body).status_code == 200


@pytest.mark.parametrize("value", ["2019/09/09", "20190909", 1567987200, "2019-02-30"])
def test_dates_must_be_iso_strings(value: Any) -> None:
    body = mutate("classification_request", ["targets", 0, "transacted_on"], value)
    assert_invalid("classifications", body, "targets.0.transacted_on")


@pytest.mark.parametrize("value", ["false", 0, None])
def test_booleans_are_strict(value: Any) -> None:
    body = mutate("classification_request", ["targets", 0, "is_user_overridden"], value)
    assert_invalid("classifications", body, "targets.0.is_user_overridden")


def test_unknown_fields_are_rejected_at_every_level() -> None:
    assert_invalid("classifications", mutate("classification_request", ["user_id"], 1), "user_id")
    assert_invalid(
        "classifications",
        mutate("classification_request", ["targets", 0, "tx_type"], "EXPENSE"),
        "targets.0.tx_type",
    )


@pytest.mark.parametrize(
    ("path", "name", "field"),
    [
        ("classifications", "classification_request", ["request_id"]),
        ("classifications", "classification_request", ["as_of_date"]),
        ("classifications", "classification_request", ["ledger_version"]),
        ("classifications", "classification_request", ["history"]),
        ("forecasts", "forecast_request", ["profile_version"]),
        ("forecasts", "forecast_request", ["transactions", 0, "billing_day"]),  # nullable도 필수
        ("anomaly-detections", "anomaly_request", ["baseline"]),
    ],
)
def test_required_fields(path: str, name: str, field: list[str | int]) -> None:
    assert_invalid(path, remove(name, field))


def test_nullable_billing_day_accepts_null() -> None:
    body = mutate("forecast_request", ["transactions", 0, "billing_day"], None)
    assert post("forecasts", body).status_code == 200


def test_negative_versions_are_rejected() -> None:
    assert_invalid("forecasts", mutate("forecast_request", ["analysis_version"], -1))
    assert_invalid(
        "classifications", mutate("classification_request", ["targets", 0, "version"], -1)
    )


def _anomaly_items(count: int, start_id: int) -> list[dict[str, Any]]:
    return [
        {
            "transaction_id": start_id + i,
            "transacted_on": "2019-01-01",
            "category": "Restaurants",
            "amount_krw": 1000,
        }
        for i in range(count)
    ]


def _anomaly_body(targets: int, baseline: int) -> dict[str, Any]:
    body = load("anomaly_request")
    body["targets"] = [dict(item, version=0) for item in _anomaly_items(targets, 1)]
    for item in body["targets"]:
        item["transacted_on"] = "2019-09-22"
    body["baseline"] = _anomaly_items(baseline, 10_000)
    return body


def test_anomaly_request_limits_are_inclusive() -> None:
    response = post("anomaly-detections", _anomaly_body(200, 5000))
    assert response.status_code == 200
    assert len(response.json()["results"]) == 200


@pytest.mark.parametrize(
    ("targets", "baseline", "field"), [(201, 0, "targets"), (1, 5001, "baseline")]
)
def test_anomaly_request_over_limit_is_rejected_not_truncated(
    targets: int, baseline: int, field: str
) -> None:
    assert_invalid("anomaly-detections", _anomaly_body(targets, baseline), field)


def test_duplicate_transaction_ids_are_rejected() -> None:
    body = load("classification_request")
    body["targets"].append(dict(body["targets"][0]))
    assert_invalid("classifications", body)


def test_same_transaction_in_targets_and_history_must_match() -> None:
    body = load("classification_request")
    same = {
        k: v for k, v in body["targets"][0].items() if k not in ("version", "is_user_overridden")
    }
    body["history"].append(same)
    response = post("classifications", body)
    assert response.status_code == 200
    # 같은 거래가 두 목록에 있어도 한 번만 센다 (두 번 세면 9월에 2건이 되어 VARIABLE)
    assert response.json() == load("classification_response")

    body["history"][-1] = dict(same, amount_krw=same["amount_krw"] + 1)
    assert_invalid("classifications", body)


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("basis_start", "2019-07-02"),  # 월 첫날이 아님
        ("basis_end", "2019-09-29"),  # as_of_date 달 직전 날이 아님
        ("basis_calendar_days", 91),  # 기간 길이와 다름
        ("observed_days", 93),  # 달력 일수보다 큼
        ("as_of_date", "2019-11-01"),
    ],
)
def test_forecast_basis_period_must_be_consistent(field: str, value: Any) -> None:
    assert_invalid("forecasts", mutate("forecast_request", [field], value))


def test_forecast_transactions_must_be_inside_basis_period() -> None:
    body = mutate("forecast_request", ["transactions", 0, "transacted_on"], "2019-10-01")
    assert_invalid("forecasts", body)


def test_unknown_expense_type_is_rejected() -> None:
    body = mutate("forecast_request", ["transactions", 0, "expense_type"], "fixed")
    assert_invalid("forecasts", body, "transactions.0.expense_type")


# ----- 422: 데이터 부족 -----


def test_forecast_with_29_observed_days_returns_422() -> None:
    response = post("forecasts", mutate("forecast_request", ["observed_days"], 29))

    assert response.status_code == 422
    body = response.json()
    assert body["code"] == "INSUFFICIENT_TRANSACTION_DATA"
    assert body["message"] == "observed_days 29 < 30"
    assert body["errors"] == []
    ErrorResponse.model_validate(body)


def test_forecast_with_30_observed_days_is_calculated() -> None:
    response = post("forecasts", mutate("forecast_request", ["observed_days"], 30))
    assert response.status_code == 200

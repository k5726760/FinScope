"""P4 수동 검증 파일(docs/manual-test/p4)의 예상 결과가 실제 구현과 맞는지 확인한다.

README의 예상값이 틀리면 사용자 수동 검증이 헛돌기 때문에 자동으로 묶어 둔다 (P3의
ManualFixtureFilesUnitTest와 같은 목적). 이 테스트가 통과해도 사용자 수동 검증은 별도로 남는다.
"""

from pathlib import Path
from typing import Any

import pytest
from fastapi.testclient import TestClient

from app.main import app
from tests.conftest import AUTH_HEADERS

MANUAL = Path(__file__).resolve().parents[2] / "docs" / "manual-test" / "p4"
client = TestClient(app)


def send(name: str, path: str, headers: dict[str, str] | None = None) -> Any:
    return client.post(
        f"/internal/v1/{path}",
        content=(MANUAL / name).read_bytes(),
        headers={
            "Content-Type": "application/json",
            **(AUTH_HEADERS if headers is None else headers),
        },
    )


@pytest.mark.parametrize("headers", [{}, {"X-Internal-Token": "wrong-token"}])
def test_m02_without_or_wrong_token_is_401(headers: dict[str, str]) -> None:
    response = send("03_classification_api_example.json", "classifications", headers)
    assert (response.status_code, response.json()["code"]) == (401, "UNAUTHORIZED")


def test_m03_classification_api_example() -> None:
    body = send("03_classification_api_example.json", "classifications").json()
    assert body["results"] == [
        {
            "transaction_id": 790,
            "version": 0,
            "expense_type": "FIXED",
            "classification_reason": "RECURRING_PATTERN",
            "billing_day": 9,
        }
    ]


def test_m04_classification_rules() -> None:
    body = send("04_classification_rules.json", "classifications").json()
    assert [
        (r["transaction_id"], r["expense_type"], r["classification_reason"], r["billing_day"])
        for r in body["results"]
    ] == [
        (3, "VARIABLE", "DEFAULT", None),
        (4, "FIXED", "CATEGORY_RULE", 25),
    ]


def test_m05_anomaly_boundary() -> None:
    results = send("05_anomaly_boundary.json", "anomaly-detections").json()["results"]
    assert [(r["is_anomaly"], r["anomaly_reason"], r["anomaly_score"]) for r in results] == [
        (True, "Z_SCORE", "2.500"),
        (False, None, "2.500"),
    ]
    assert {(r["sample_size"], r["sample_mean"], r["sample_std"]) for r in results} == {
        (10, "6000.00", "4000.00")
    }


def test_m06_anomaly_api_example_is_insufficient() -> None:
    result = send("06_anomaly_api_example.json", "anomaly-detections").json()["results"][0]
    assert (result["anomaly_reason"], result["sample_size"], result["anomaly_score"]) == (
        "INSUFFICIENT_SAMPLES",
        1,
        None,
    )


def test_m07_forecast_hand_calculated() -> None:
    body = send("07_forecast_hand_calculated.json", "forecasts").json()
    assert (
        body["predicted_monthly_expense"],
        body["long_term_monthly_expense"],
        body["fixed_monthly_total"],
        body["variable_daily_average"],
        body["anomaly_total"],
        body["coverage_ratio"],
        body["low_confidence"],
    ) == (1_260_000, 1_254_375, 950_000, "10000.00", 500_000, "1.00", False)


def test_m08_forecast_29_days_is_422() -> None:
    response = send("08_forecast_insufficient_29_days.json", "forecasts")
    assert response.status_code == 422
    assert (response.json()["code"], response.json()["errors"]) == (
        "INSUFFICIENT_TRANSACTION_DATA",
        [],
    )


def test_m09_forecast_low_coverage() -> None:
    body = send("09_forecast_low_coverage.json", "forecasts").json()
    assert (
        body["predicted_monthly_expense"],
        body["variable_daily_average"],
        body["coverage_ratio"],
        body["low_confidence"],
    ) == (
        1_297_805,
        "11219.51",
        "0.89",
        True,
    )


@pytest.mark.parametrize(
    ("name", "path", "field"),
    [
        ("10_invalid_amount_float.json", "classifications", "targets.0.amount_krw"),
        ("11_invalid_unknown_field.json", "classifications", "user_id"),
        ("12_anomaly_targets_201.json", "anomaly-detections", "targets"),
        ("13_forecast_basis_mismatch.json", "forecasts", "request"),
    ],
)
def test_m10_to_m13_invalid_requests_are_400(name: str, path: str, field: str) -> None:
    response = send(name, path)
    assert (response.status_code, response.json()["code"]) == (400, "INVALID_REQUEST")
    assert response.json()["errors"][0]["field"] == field


def test_m14_forecast_api_example() -> None:
    body = send("14_forecast_api_example.json", "forecasts").json()
    assert (body["predicted_monthly_expense"], body["fixed_schedule"]) == (
        14_378,
        [{"name": "Spotify", "amount": 14_378, "billing_day": 9}],
    )


def test_m15_recurring_requires_allowed_categories_for_all_three() -> None:
    results = send("15_classification_recurring_categories.json", "classifications").json()[
        "results"
    ]
    assert [
        (r["transaction_id"], r["expense_type"], r["classification_reason"], r["billing_day"])
        for r in results
    ] == [
        (13, "FIXED", "RECURRING_PATTERN", 5),
        (23, "VARIABLE", "DEFAULT", None),
    ]

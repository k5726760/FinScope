"""단계 1 공통 기반: 설정·내부 인증·공통 오류 형식·금액 반올림·날짜 계산."""

import re
from datetime import date
from decimal import Decimal
from fractions import Fraction

import pytest
from fastapi.testclient import TestClient

from app.config import ConfigurationError, Settings
from app.domain.dates import days_in_month, minus_months, shift_month
from app.main import app, create_app
from app.money import ceil_won, convert_to_krw, to_decimal_string
from tests.conftest import AUTH_HEADERS, TEST_INTERNAL_TOKEN

client = TestClient(app)
PROTECTED = "/internal/v1/classifications"
KST_TIMESTAMP = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\+09:00$")


# ----- 설정 (A7) -----


@pytest.mark.parametrize(
    "environ", [{}, {"ANALYTICS_INTERNAL_TOKEN": ""}, {"ANALYTICS_INTERNAL_TOKEN": "  "}]
)
def test_missing_or_blank_token_fails_startup(environ: dict[str, str]) -> None:
    with pytest.raises(ConfigurationError):
        Settings.from_env(environ)


def test_create_app_fails_without_token(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("ANALYTICS_INTERNAL_TOKEN", raising=False)
    with pytest.raises(ConfigurationError):
        create_app()


def test_settings_repr_hides_token() -> None:
    settings = Settings.from_env({"ANALYTICS_INTERNAL_TOKEN": "fake-secret-value"})
    assert settings.internal_token == "fake-secret-value"
    assert "fake-secret-value" not in repr(settings)


# ----- 내부 인증 -----


def test_health_needs_no_token() -> None:
    assert client.get("/internal/v1/health").status_code == 200


@pytest.mark.parametrize(
    "headers", [{}, {"X-Internal-Token": "wrong-token"}, {"X-Internal-Token": ""}]
)
def test_protected_endpoint_rejects_missing_or_wrong_token(headers: dict[str, str]) -> None:
    response = client.post(PROTECTED, json={}, headers=headers)

    assert response.status_code == 401
    body = response.json()
    assert body["code"] == "UNAUTHORIZED"
    assert body["errors"] == []
    assert TEST_INTERNAL_TOKEN not in response.text
    assert "wrong-token" not in response.text


def test_authentication_is_checked_before_body_validation() -> None:
    response = client.post(
        PROTECTED, content=b"{not json", headers={"Content-Type": "application/json"}
    )
    assert response.status_code == 401


# ----- 공통 오류 형식 -----


def test_error_body_has_common_shape_and_echoes_request_id() -> None:
    response = client.post(
        PROTECTED,
        content=b"{not json",
        headers={**AUTH_HEADERS, "Content-Type": "application/json", "X-Request-Id": "req-123"},
    )

    assert response.status_code == 400
    body = response.json()
    assert set(body) == {"code", "message", "timestamp", "trace_id", "errors"}
    assert body["code"] == "INVALID_REQUEST"
    assert body["trace_id"] == "req-123"
    assert response.headers["X-Request-Id"] == "req-123"
    assert KST_TIMESTAMP.match(body["timestamp"])
    assert body["errors"] and {"field", "reason"} == set(body["errors"][0])


def test_trace_id_is_generated_when_header_missing() -> None:
    response = client.post(PROTECTED, json={})
    assert response.json()["trace_id"]
    assert response.headers["X-Request-Id"] == response.json()["trace_id"]


def test_unknown_internal_path_returns_404_in_common_format() -> None:
    response = client.get("/internal/v1/nothing-here", headers=AUTH_HEADERS)

    assert response.status_code == 404
    assert response.json()["code"] == "RESOURCE_NOT_FOUND"


def test_unexpected_exception_returns_500_without_internal_details() -> None:
    failing_app = create_app(Settings(internal_token="another-fake-token"))

    @failing_app.get("/internal/v1/boom")
    def boom() -> None:
        raise RuntimeError("internal detail that must not leak")

    response = TestClient(failing_app, raise_server_exceptions=False).get(
        "/internal/v1/boom", headers={"X-Internal-Token": "another-fake-token"}
    )

    assert response.status_code == 500
    body = response.json()
    assert set(body) == {"code", "message", "timestamp", "trace_id", "errors"}
    assert (body["code"], body["errors"]) == ("INTERNAL_ERROR", [])
    assert "internal detail" not in response.text
    assert "Traceback" not in response.text


# ----- 금액 반올림 (A2) -----


@pytest.mark.parametrize(
    ("value", "places", "expected"),
    [
        (Fraction(28044295, 1000), 2, "28044.30"),  # 정확히 .xx5 → HALF_UP
        (Fraction(28044294, 1000), 2, "28044.29"),
        (Fraction(1, 200), 2, "0.01"),
        (Fraction(1, 3), 2, "0.33"),
        (Fraction(5746, 1000), 3, "5.746"),
        (Fraction(-25, 10), 0, "-3"),  # 음수도 0에서 먼 쪽
        (Fraction(-4, 10000), 3, "0.000"),  # -0.000으로 쓰지 않는다
        (Decimal("1"), 2, "1.00"),
        (7, 0, "7"),
    ],
)
def test_to_decimal_string_half_up(
    value: Fraction | Decimal | int, places: int, expected: str
) -> None:
    assert to_decimal_string(value, places) == expected


def test_ceil_won_rounds_up_only_when_fraction_remains() -> None:
    assert ceil_won(Fraction(28392473, 10)) == 2839248
    assert ceil_won(Fraction(2839248)) == 2839248
    assert ceil_won(Fraction(1, 10**30)) == 1


@pytest.mark.parametrize(
    ("usd", "krw"),
    [("1.75", 2354), ("10.10", 13585), ("9200", 12374000), ("0.01", 13)],
)
def test_convert_to_krw_uses_half_up(usd: str, krw: int) -> None:
    # 1.75 × 1345 = 2353.75 → 2354, 10.10 × 1345 = 13584.5 → 13585 (정확히 .5는 올림)
    assert convert_to_krw(Decimal(usd)) == krw


# ----- 날짜 (A5) -----


@pytest.mark.parametrize(
    ("day", "months", "expected"),
    [
        (date(2020, 2, 29), 12, date(2019, 2, 28)),  # 윤년 → 평년 말일
        (date(2019, 3, 31), 1, date(2019, 2, 28)),
        (date(2020, 3, 31), 1, date(2020, 2, 29)),
        (date(2019, 9, 22), 12, date(2018, 9, 22)),
        (date(2019, 1, 15), 2, date(2018, 11, 15)),
        (date(2021, 2, 28), 12, date(2020, 2, 28)),
    ],
)
def test_minus_months_clamps_to_month_end(day: date, months: int, expected: date) -> None:
    assert minus_months(day, months) == expected


def test_shift_month_and_days_in_month() -> None:
    assert shift_month(2019, 1, -2) == (2018, 11)
    assert shift_month(2019, 12, 1) == (2020, 1)
    assert days_in_month(2020, 2) == 29
    assert days_in_month(2019, 2) == 28
    assert days_in_month(2019, 10) == 31

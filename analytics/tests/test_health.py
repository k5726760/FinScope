from fastapi.testclient import TestClient

from app.main import ANALYTICS_VERSION, HealthResponse, app

client = TestClient(app)


def test_health_returns_up_with_version() -> None:
    response = client.get("/internal/v1/health")

    assert response.status_code == 200
    assert response.json() == {"status": "UP", "analytics_version": ANALYTICS_VERSION}


def test_health_contract_matches_api_example() -> None:
    # API.md §7.5 예시 JSON을 그대로 파싱한다 (API.md §8.2, extra="forbid")
    parsed = HealthResponse.model_validate({"status": "UP", "analytics_version": "rules-v4.1"})

    assert parsed.analytics_version == "rules-v4.1"

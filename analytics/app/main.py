"""Analytics Engine (FastAPI, Stateless).

- DB에 접속하지 않는다. 필요한 거래 데이터는 Core(Spring Boot)가 요청 본문으로 보낸다 (AGENTS §1.2).
- 내부 API 기본 경로는 /internal/v1, JSON 필드는 snake_case (API.md §7).
- 분석 기능(classifications, forecasts, anomaly-detections)은 P4에서 구현한다.

실행 (analytics 폴더에서):
    .venv\\Scripts\\python.exe -m uvicorn app.main:app --port 8000
"""

from typing import Literal

from fastapi import FastAPI
from pydantic import BaseModel, ConfigDict

ANALYTICS_VERSION = "rules-v4.1"

app = FastAPI(title="Analytics Engine", version=ANALYTICS_VERSION)


class HealthResponse(BaseModel):
    model_config = ConfigDict(extra="forbid")

    status: Literal["UP"]
    analytics_version: str


@app.get("/internal/v1/health", response_model=HealthResponse)
def health() -> HealthResponse:
    """Docker healthcheck용. 인증 불필요 (API.md §7.5)."""
    return HealthResponse(status="UP", analytics_version=ANALYTICS_VERSION)

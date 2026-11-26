"""Analytics Engine (FastAPI, Stateless).

- DB에 접속하지 않는다. 필요한 거래 데이터는 Core(Spring Boot)가 요청 본문으로 보낸다 (AGENTS §1.2).
- 내부 API 기본 경로는 /internal/v1, JSON 필드는 snake_case (API.md §7).
- 분석 기준일은 요청의 as_of_date만 쓴다. 자기 시계를 쓰지 않는다 (SPEC §3.0).
- `ANALYTICS_INTERNAL_TOKEN`이 없거나 비어 있으면 기동하지 않는다 (P4 결정 A7).

실행 (analytics 폴더에서, PowerShell). 외부에 공개하지 않도록 127.0.0.1에만 바인딩한다:
    $env:ANALYTICS_INTERNAL_TOKEN = '<로컬 전용 임의 값>'
    .venv\\Scripts\\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000
"""

from typing import Literal

from fastapi import FastAPI
from pydantic import BaseModel, ConfigDict

from app.api import router
from app.config import Settings
from app.errors import register_error_handlers
from app.openapi_docs import install_openapi
from app.security import install_request_middleware
from app.version import ANALYTICS_VERSION

__all__ = ["ANALYTICS_VERSION", "HealthResponse", "app", "create_app"]


class HealthResponse(BaseModel):
    model_config = ConfigDict(extra="forbid")

    status: Literal["UP"]
    analytics_version: str


def health() -> HealthResponse:
    """Docker healthcheck용. 인증 불필요 (API.md §7.5)."""
    return HealthResponse(status="UP", analytics_version=ANALYTICS_VERSION)


def create_app(settings: Settings | None = None) -> FastAPI:
    resolved = settings if settings is not None else Settings.from_env()
    application = FastAPI(title="Analytics Engine", version=ANALYTICS_VERSION)
    application.state.settings = resolved
    register_error_handlers(application)
    install_request_middleware(application, resolved)
    application.add_api_route(
        "/internal/v1/health", health, methods=["GET"], response_model=HealthResponse
    )
    application.include_router(router)
    install_openapi(application)
    return application


app = create_app()

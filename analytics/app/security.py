"""내부 인증 (API.md §7.1): `X-Internal-Token` 헤더가 설정값과 같아야 한다. 틀리면 401.

미들웨어로 검사해서 요청 본문 검증(400)보다 먼저 판정한다.
health는 인증 없이 응답한다 (API.md §7.5).
"""

import hmac
from collections.abc import Awaitable, Callable

from fastapi import FastAPI, Request, Response
from fastapi.security import APIKeyHeader

from app.config import Settings
from app.errors import REQUEST_ID_HEADER, error_response, resolve_trace_id

INTERNAL_TOKEN_HEADER = "X-Internal-Token"
INTERNAL_PREFIX = "/internal/v1/"
PUBLIC_PATHS = frozenset({"/internal/v1/health"})

# OpenAPI(Swagger)에 헤더 입력란을 보여주기 위한 선언. 실제 검사는 아래 미들웨어가 한다.
internal_token_scheme = APIKeyHeader(name=INTERNAL_TOKEN_HEADER, auto_error=False)


def token_matches(given: str | None, expected: str) -> bool:
    if given is None:
        return False
    return hmac.compare_digest(given.encode("utf-8"), expected.encode("utf-8"))


def install_request_middleware(app: FastAPI, settings: Settings) -> None:
    @app.middleware("http")
    async def trace_and_authenticate(
        request: Request, call_next: Callable[[Request], Awaitable[Response]]
    ) -> Response:
        trace_id = resolve_trace_id(request.headers.get(REQUEST_ID_HEADER))
        request.state.trace_id = trace_id
        path = request.url.path
        protected = path.startswith(INTERNAL_PREFIX) and path not in PUBLIC_PATHS
        given = request.headers.get(INTERNAL_TOKEN_HEADER)
        if protected and not token_matches(given, settings.internal_token):
            # 응답에 받은 토큰이나 설정 토큰을 넣지 않는다.
            return error_response(401, "UNAUTHORIZED", "내부 인증에 실패했습니다.", trace_id)
        response = await call_next(request)
        response.headers[REQUEST_ID_HEADER] = trace_id
        return response

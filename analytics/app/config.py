"""설정. 비밀 값은 환경 변수로만 받는다 (AGENTS §5, API.md §7.1)."""

import os
from collections.abc import Mapping
from dataclasses import dataclass, field

INTERNAL_TOKEN_ENV = "ANALYTICS_INTERNAL_TOKEN"


class ConfigurationError(RuntimeError):
    """필수 설정이 없어서 서비스를 시작할 수 없다."""


@dataclass(frozen=True)
class Settings:
    # repr=False: 설정 객체를 로그에 찍어도 토큰이 나오지 않게 한다.
    internal_token: str = field(repr=False)

    @classmethod
    def from_env(cls, environ: Mapping[str, str] | None = None) -> "Settings":
        """환경 변수에서 읽는다. 토큰이 없거나 비어 있으면 기동을 실패시킨다 (P4 결정 A7)."""
        env = os.environ if environ is None else environ
        token = env.get(INTERNAL_TOKEN_ENV, "")
        if not token.strip():
            raise ConfigurationError(f"{INTERNAL_TOKEN_ENV} 환경 변수가 없거나 비어 있습니다.")
        return cls(internal_token=token)

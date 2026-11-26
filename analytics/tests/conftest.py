"""테스트 공통 설정.

`app.main`은 import 시점에 `ANALYTICS_INTERNAL_TOKEN`을 읽는다(없으면 기동 실패, P4 결정 A7).
테스트는 실제 토큰 대신 아래 가짜 값만 쓴다. 이 프로세스의 환경 변수만 바꾼다.
"""

import os

TEST_INTERNAL_TOKEN = "test-only-internal-token"
os.environ["ANALYTICS_INTERNAL_TOKEN"] = TEST_INTERNAL_TOKEN

AUTH_HEADERS = {"X-Internal-Token": TEST_INTERNAL_TOKEN}

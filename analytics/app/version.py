"""분석 규칙 버전. 응답의 `analytics_version`으로 나간다 (AGENTS §1.2, DATASET §7).

규칙(임계값·계산식)을 바꾸면 이 값을 올린다. P4는 SPEC v4.7의 규칙을 그대로 구현하며,
API.md §7 예시와 같은 값을 유지한다.
"""

ANALYTICS_VERSION = "rules-v4.1"

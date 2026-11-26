"""내부 API 공통 타입 (API.md §1.2, §7.1).

- 모르는 필드는 거부한다(`extra="forbid"`).
- 정수·불리언은 엄격하게 받는다: `1.0`, `"1"`, `true`→int 같은 변환을 하지 않는다.
- 날짜는 `YYYY-MM-DD` 문자열만 받는다(유닉스 시각 숫자 등은 거부).
- 값이 없는 필드는 생략하지 않고 `null`이다(API.md §1.2). 그래서 nullable 필드도 필수다.
"""

import re
from collections.abc import Iterable
from datetime import date
from typing import Annotated, Any

from pydantic import BaseModel, BeforeValidator, ConfigDict, Field, StrictBool, StrictInt

_ISO_DATE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
MAX_AMOUNT_KRW = 999_999_999_999  # 입력 금액 상한 (API.md §1.2)


def _require_iso_date_string(value: Any) -> Any:
    if isinstance(value, date):
        return value
    if not isinstance(value, str) or not _ISO_DATE.match(value):
        raise ValueError("date must be a YYYY-MM-DD string")
    return value


IsoDate = Annotated[date, BeforeValidator(_require_iso_date_string)]
AmountKrw = Annotated[StrictInt, Field(ge=1, le=MAX_AMOUNT_KRW)]
NonNegativeInt = Annotated[StrictInt, Field(ge=0)]
TransactionId = Annotated[StrictInt, Field(ge=1)]
NonEmptyStr = Annotated[str, Field(min_length=1, strict=True)]
BillingDay = Annotated[StrictInt, Field(ge=1, le=31)]
DecimalString = Annotated[str, Field(pattern=r"^-?\d+\.\d+$")]
Bool = StrictBool


class ContractModel(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


class AnalysisRequest(ContractModel):
    """모든 분석 요청 공통 (API.md §7.1)."""

    request_id: NonEmptyStr
    as_of_date: IsoDate
    ledger_version: NonNegativeInt


def ensure_unique_ids(ids: Iterable[int], list_name: str) -> None:
    seen: set[int] = set()
    for transaction_id in ids:
        if transaction_id in seen:
            raise ValueError(f"duplicate transaction_id {transaction_id} in {list_name}")
        seen.add(transaction_id)

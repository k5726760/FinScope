# 가짜 CSV로 업로드 확인하기

이 폴더의 파일은 모두 직접 만든 가짜 데이터입니다. 실제 개인 거래가 아니며 Kaggle 원본에서 뽑은 것도 아닙니다. `KAGGLE_SAMPLE` 파일은 공개 데이터의 열 이름과 형식만 따랐고, `DOMESTIC_CARD`는 실제 카드사 규격이 아니라 이 프로젝트에서 정한 가상 형식(`SOLO-CARD-V1`)입니다. 파일에 나오는 카드와 가게 이름은 보기로 적은 것이며 해당 회사와 관계가 없습니다.

파일의 행 수, 환산 금액, 실패 사유, 같은 거래로 판정되는지는 자동 테스트 `ManualFixtureFilesUnitTest`가 확인합니다. 실제로 올렸을 때의 저장, 중복, 경고 건수는 2026년 11월에 Swagger로 직접 확인했습니다.

## 준비

1. [README의 로컬 실행](../../../README.md#로컬-실행) 순서로 서버와 메일 수신기를 켭니다.
2. 회원가입, 이메일 인증, 로그인을 마칩니다. 이메일을 인증하지 않으면 업로드가 `403`으로 막힙니다.
3. 화면의 CSV 업로드 메뉴를 쓰거나, Swagger UI(`http://localhost:8080/swagger-ui.html`)에서 로그인 토큰을 넣고 `POST /api/v1/me/imports`를 호출합니다.

API로 올릴 때 넣는 값은 다음과 같습니다.

| 값 | `KAGGLE_SAMPLE` | `DOMESTIC_CARD` |
|---|---|---|
| `exchangeRate` | 필수. 예: `1345`(1달러 = 1,345원) | 비움. 원화 파일이라 넣으면 `400` |
| `Idempotency-Key` 헤더 | 업로드마다 새 값(UUID) | 같음 |

업로드는 `202`로 접수만 하고 실제 저장은 워커가 합니다. 2~3초 뒤 `GET /api/v1/me/imports/{importId}`에서 결과를 봅니다.

## 파일별 예상 결과

**새 계정에서 위에서부터 차례로** 올렸을 때의 결과입니다. 앞에서 올린 거래가 중복과 경고에 영향을 주므로 순서가 바뀌면 숫자가 달라집니다.

| 파일 | 유형, 환율 | 결과 | 확인할 점 |
|---|---|---|---|
| `01_kaggle_basic.csv` | Kaggle, 1345 | 7건 저장 | 카드대금 이체는 저장하지만 소비 집계에서 뺌 |
| `02_kaggle_reordered.csv` | Kaggle, 1345 | 저장 0, 중복 7 | 01과 행 순서만 다름 |
| `03_kaggle_overlap.csv` | Kaggle, 1345 | 저장 2, 중복 1 | 기간이 겹치는 파일 |
| `04_kaggle_amazon_only.csv` | Kaggle, **1300** | 저장 0, 중복 1 | 환율이 달라도 같은 달러 거래로 봄 |
| `05_card_refunds_utf8.csv` | 카드 | 저장 6, 경고 2 | 취소 1건은 원거래와 연결. 금액이 다르거나 원거래가 없는 취소 2건은 경고 |
| `06_card_late_original_cp949.csv` | 카드 | 저장 2 | CP949 파일. 05에서 원거래가 없던 취소가 이제 연결돼 05의 경고가 1건 줄어듦 |
| `07_card_fail_rate_over_half.csv` | 카드 | `FAILED`, 저장 0 | 절반 넘게 실패하면 전체를 저장하지 않음(`FAILURE_RATE_EXCEEDED`) |
| `08_card_half_failed.csv` | 카드 | 저장 1, 실패 1 | 정확히 절반 실패는 저장함 |
| `09_card_future_date.csv` | 카드 | 저장 1, 실패 1 | 미래 날짜 행만 실패(`FUTURE_DATE`) |
| `10_card_header_only.csv` | 카드 | `FAILED` | 거래가 없는 파일(`NO_DATA_ROWS`) |
| `11_not_csv.txt` | 아무 유형 | `400 INVALID_FILE_FORMAT` | 접수하지 않음 |

- 05를 올리기 전에 `2026-11-03`, `김밥천국`, `8000`원 지출을 직접 등록하면 경고가 3건이 됩니다. 직접 등록한 거래와 겹칠 수 있다는 경고이며, 두 거래는 모두 남습니다.
- 01을 새 `Idempotency-Key`로 한 번 더 올리면 `200`과 처음 업로드의 번호(`duplicateOf`)가 옵니다.
- 원화 환산은 행마다 반올림합니다. 예: 11.11달러 × 1,345 = 14,942.95 → 14,943원.

이 파일들은 업로드와 중복 처리를 보기 위한 것이라 예측에 필요한 30일치 기록은 채우지 못합니다.

`docs/manual-test/p4`의 JSON은 분석 서버 API의 요청 예시이며, 역시 가짜 데이터입니다. `analytics/tests/test_manual_fixtures.py`가 확인합니다.

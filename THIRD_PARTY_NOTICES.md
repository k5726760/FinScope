# 외부 자료와 생성 자료 고지

[MIT 라이선스](LICENSE)는 이 프로젝트의 소스 코드와 문서에만 적용됩니다. 아래 자료에는 적용되지 않습니다.

## 글꼴

| 글꼴 | 위치 | 라이선스 |
|---|---|---|
| Pretendard 1.3.9 | `frontend/public/fonts/pretendard/` | SIL Open Font License 1.1. [원문](frontend/public/fonts/pretendard/LICENSE.txt), [출처와 파일 해시](frontend/public/fonts/pretendard/SOURCE.md) |
| Poppins | 로고 글자 모양에 사용. 글꼴 파일은 넣지 않음 | SIL Open Font License 1.1. [원문](frontend/src/assets/brand/Poppins-OFL.txt) |

글꼴 파일은 수정하지 않았습니다. 두 라이선스 모두 글꼴만 따로 판매하는 것을 허용하지 않습니다.

## 공개 데이터

분석 규칙을 확인할 때 Kaggle의 공개 금융 데이터를 로컬에서만 사용했습니다. **원본과 가공한 거래 자료는 이 저장소에 없습니다.** 출처, 게시자, 라이선스 표기, 확인하지 못한 점은 [DATASET.md](DATASET.md)에 있습니다. 저장소의 CSV와 JSON 예시는 직접 만든 가짜 데이터입니다.

## AI로 생성한 디자인 자료

아래 자료는 **프로젝트 작성자가 직접 쓴 프롬프트로 ChatGPT(OpenAI)를 사용해 만든 AI 생성 결과물**입니다. 사람이 직접 그린 작품이 아닙니다.

| 자료 | 위치 |
|---|---|
| 로고, 심볼, 기본 프로필 그림 | `frontend/src/assets/brand/*.svg`, `frontend/public/brand/` |
| 첫 화면의 장면 이미지 5장 | `frontend/public/landing/*.png` |
| 메뉴 아이콘의 경로 데이터 | `frontend/src/components/base/icons.ts` |

`icons.ts`의 `mailcheck`, `mailx`, `pin`, `wrench`, `calendarclock`, `alert`는 ChatGPT 결과물이 아니라 화면을 구현하면서 추가한 것입니다. `docs/images/*.jpg`는 실제 실행 화면을 캡처한 이미지이며 위 로고와 아이콘이 보입니다.

- **권리:** [OpenAI 이용약관](https://openai.com/policies/terms-of-use/)(2026-01-01 시행)은 법이 허용하는 범위에서 결과물의 권리가 이용자에게 있다고 정합니다. 다만 다른 이용자가 비슷한 결과물을 받을 수 있고, 다른 사람의 권리를 침해하지 않는다고 보증하지도 않습니다. 따라서 이 자료에 독점적인 저작권이나 상표권이 있다고 주장하지 않습니다.
- **사용 범위:** 이 프로젝트의 화면을 구성하는 자료로 공개하며, MIT 라이선스나 그 밖의 별도 사용 허락을 붙이지 않습니다.
- **글꼴:** 로고의 글자 모양은 Poppins를 바탕으로 하며 위 OFL 고지를 유지합니다.
- **내용:** 장면 이미지와 화면 이미지의 금액과 거래는 가짜 데이터입니다. 실제 사용자 정보가 아닙니다.

## 라이브러리

라이브러리는 저장소에 복사하지 않고 설치할 때 내려받으며 각자의 라이선스를 따릅니다. 목록과 버전은 `backend/build.gradle`, `frontend/package-lock.json`, `analytics/requirements.txt`, `analytics/requirements-dev.txt`에 있습니다. 예외로 Gradle Wrapper(`backend/gradlew`, `backend/gradlew.bat`, `backend/gradle/wrapper/`)는 저장소에 들어 있으며 Apache License 2.0입니다.

# 외부 자료 고지

[MIT 라이선스](LICENSE)는 이 프로젝트에서 직접 작성한 소스 코드와 문서에만 적용됩니다. 아래 자료에는 적용되지 않습니다.

## 글꼴

| 글꼴 | 위치 | 라이선스 |
|---|---|---|
| Pretendard 1.3.9 | `frontend/public/fonts/pretendard/` | SIL Open Font License 1.1. [원문](frontend/public/fonts/pretendard/LICENSE.txt), [출처와 파일 해시](frontend/public/fonts/pretendard/SOURCE.md) |
| Poppins | 로고 글자 모양에 사용. 글꼴 파일은 넣지 않음 | SIL Open Font License 1.1. [원문](frontend/src/assets/brand/Poppins-OFL.txt) |

글꼴 파일은 수정하지 않았습니다. 두 라이선스 모두 글꼴만 따로 판매하는 것을 허용하지 않습니다.

## 공개 데이터

분석 규칙을 확인할 때 Kaggle의 공개 금융 데이터를 로컬에서만 사용했습니다. **원본과 가공한 거래 자료는 이 저장소에 없습니다.** 출처, 게시자, 라이선스 표기, 확인하지 못한 점은 [DATASET.md](DATASET.md)에 있습니다. 저장소의 CSV와 JSON 예시는 직접 만든 가짜 데이터입니다.

## 제작 출처를 확인하지 못한 디자인 자료

아래 자료는 누가 어떤 도구로 만들었는지에 대한 기록이 없어 **재배포할 수 있는지 확인하지 못했습니다.** 확인할 때까지 MIT 라이선스 적용 대상에서 제외하며, 사용을 허락하는 것으로 보지 않습니다.

| 자료 | 위치 |
|---|---|
| 로고, 심볼, 기본 프로필 그림 | `frontend/src/assets/brand/*.svg`, `frontend/public/brand/` |
| 첫 화면의 장면 이미지 5장 | `frontend/public/landing/*.png` |
| 메뉴 아이콘의 경로 데이터 | `frontend/src/components/base/icons.ts` |
| 위 자료가 보이는 화면 이미지 | `docs/images/*.jpg` |

장면 이미지와 화면 이미지에 나오는 금액, 거래, 이메일은 실제 사용자의 것이 아니라 가짜 데이터입니다.

## 라이브러리

라이브러리는 저장소에 복사하지 않고 설치할 때 내려받으며 각자의 라이선스를 따릅니다. 목록과 버전은 `backend/build.gradle`, `frontend/package-lock.json`, `analytics/requirements.txt`, `analytics/requirements-dev.txt`에 있습니다. 예외로 Gradle Wrapper(`backend/gradlew`, `backend/gradlew.bat`, `backend/gradle/wrapper/`)는 저장소에 들어 있으며 Apache License 2.0입니다.

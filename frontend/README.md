# FinScope 프론트엔드

FinScope의 웹 화면입니다. 서비스 소개, 서버와 DB를 포함한 전체 실행 순서는 [루트 README](../README.md)에 있습니다.

## 기술 스택

- Vue 3.5, TypeScript 6, Vite 8
- Pinia(로그인 상태), Vue Router, Axios, Chart.js
- Vitest와 Vue Test Utils, vue-tsc, ESLint, oxlint

버전은 `package-lock.json`에 고정되어 있습니다.

## 준비

Node.js 26이 필요합니다(`.nvmrc`). 아래 명령은 모두 `frontend` 폴더에서 실행합니다.

```powershell
npm ci
```

## 실행

```powershell
npm run dev
```

`http://localhost:5173`으로 접속합니다. 메일 링크와 서버의 허용 주소가 이 포트에 맞춰져 있어, 포트가 사용 중이면 다른 포트로 옮기지 않고 실행이 실패합니다.

### 실제 API 연결(기본)

`/api` 요청을 `http://localhost:8080`의 Spring Boot 서버로 전달합니다. 서버, DB, 분석 서버를 먼저 켜야 하며 순서는 [루트 README의 로컬 실행](../README.md#로컬-실행)을 따릅니다.

### Mock

서버 없이 화면만 볼 때 씁니다. `.env.example`을 `.env.local`로 복사하고 값을 바꾼 뒤 개발 서버를 다시 켭니다.

```text
VITE_USE_MOCK=true
```

- 개발 서버에서만 동작하며 운영 빌드에는 포함되지 않습니다.
- 가짜 계정은 `src/mocks/install.ts`, 로그인 값과 상황별 응답은 `src/mocks/authMocks.ts`에 있습니다.
- 응답을 흉내 낼 뿐이므로 Mock에서 확인한 것을 실제 API 검증으로 보지 않습니다.

`VITE_`로 시작하는 값은 브라우저에 그대로 공개되므로 비밀값을 넣지 않습니다.

## 검사와 빌드

```powershell
npm run lint
npm run type-check
npm run test:unit -- --run
npm run build
```

- `lint`는 oxlint와 ESLint를 차례로 실행합니다. Windows 스마트 앱 컨트롤이 켜져 있으면 oxlint가 차단될 수 있습니다.
- 단위 테스트는 실제 API를 부르지 않습니다.
- 빌드 결과는 `dist`에 생기며 `npm run preview`로 볼 수 있습니다.

## 폴더 구조

```text
src/api          요청, 응답 형식 검사, 오류 처리
src/app          라우터, 접근 제어, 로그인 상태
src/components   공통 컴포넌트, 레이아웃, 차트
src/composables  목록, 재시도, 분석 대기 처리
src/features     기능별 화면
src/mocks        개발용 Mock
src/stores       Pinia 저장소
```

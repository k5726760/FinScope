-- PY Y1 (SPEC §11.2, SCHEMA §13.1): users 닉네임·프로필 버전
-- nickname: 표시용 닉네임. NULL = 미등록(기존 사용자 포함). 중복 허용(유일 인덱스 없음). 식별·로그인·권한 판정에 쓰지 않는다.
--   허용 문자(한글 완성형·영문·숫자·_·-)·예약어·NFC·앞뒤 공백 제거는 애플리케이션 검증이고, DB는 길이와 공백 없음만 확인한다.
--   빈 문자열은 길이 조건으로 거부된다(앱은 빈 값을 NULL로 저장한다).
-- profile_version: 닉네임(Y1)·프로필 사진(Y2)이 실제로 바뀔 때만 +1. GET /api/v1/me의 ETag 값이다. token_version·분석 근거 버전
--   (ledger_version·analysis_version)·재무 프로필 version과 별개이며 Outbox 이벤트를 만들지 않는다.
-- 기존 행은 nickname NULL, profile_version 0이 된다(NULL 추가와 상수 DEFAULT라 테이블을 다시 쓰지 않는다). 데이터 이동·백필·인덱스 없음.
-- CHECK의 NULL 비교: nickname은 IS NULL로 먼저 거르므로 결과가 NULL(UNKNOWN)이 되지 않는다. profile_version은 NOT NULL이다(AGENTS §8).
-- 이 파일은 Y1 코드와 같은 커밋으로만 나간다.

ALTER TABLE users ADD COLUMN nickname VARCHAR(12) NULL;

ALTER TABLE users ADD COLUMN profile_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE users
    ADD CONSTRAINT ck_users_nickname_format
        CHECK (nickname IS NULL OR (char_length(nickname) BETWEEN 2 AND 12 AND nickname !~ '[[:space:]]'));

ALTER TABLE users ADD CONSTRAINT ck_users_profile_version CHECK (profile_version >= 0);

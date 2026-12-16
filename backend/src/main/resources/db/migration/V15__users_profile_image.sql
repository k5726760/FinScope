-- PY Y2 (SPEC §11.3, SCHEMA §13.2): users 프로필 사진
-- profile_image_key: 사진 저장 폴더 기준 파일 이름(서버가 만든 소문자 UUID + .jpg). NULL = 미등록(기존 사용자 포함, 프론트 기본 아이콘).
--   사용자의 원본 파일명·경로는 저장하지 않는다. 키는 응답에 나가지 않는다(외부에는 hasProfileImage만).
-- profile_image_updated_at: 사진을 마지막으로 등록·변경한 시각. 키와 함께 NULL이거나 함께 값이 있다.
-- 사진 등록·변경·삭제는 Y1의 profile_version을 함께 +1 한다(닉네임과 같은 ETag, 새 버전 컬럼 없음).
--   token_version·분석 근거 버전(ledger_version·analysis_version)과 별개이며 Outbox 이벤트를 만들지 않는다.
-- 기존 행은 두 컬럼 모두 NULL이 된다(NULL 추가라 테이블을 다시 쓰지 않는다). 데이터 이동·백필·인덱스 없음.
-- CHECK의 NULL 비교(AGENTS §8): 키 형식은 IS NULL로 먼저 거르고, 짝 조건은 num_nonnulls(항상 정수)라 결과가 NULL이 되지 않는다.
-- 이 파일은 Y2 코드와 같은 커밋으로만 나간다. V1~V14는 바꾸지 않는다.

ALTER TABLE users ADD COLUMN profile_image_key VARCHAR(40) NULL;

ALTER TABLE users ADD COLUMN profile_image_updated_at TIMESTAMPTZ NULL;

ALTER TABLE users
    ADD CONSTRAINT ck_users_profile_image_key
        CHECK (profile_image_key IS NULL
            OR profile_image_key ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.jpg$');

ALTER TABLE users
    ADD CONSTRAINT ck_users_profile_image_pair
        CHECK (num_nonnulls(profile_image_key, profile_image_updated_at) IN (0, 2));

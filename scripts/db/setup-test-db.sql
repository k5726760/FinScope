-- 테스트 전용 DB·계정 생성 (AGENTS §9.4). setup-test-db.ps1이 psql 변수로 이름을 넘긴다.
-- 이미 있는 DB·계정은 지우거나 초기화하지 않는다. 개발용 DB는 건드리지 않는다.
\encoding UTF8
\set ON_ERROR_STOP on
\getenv test_pw TEST_DB_PASSWORD

-- 같은 이름의 DB가 다른 소유자로 이미 있으면 중단한다 (남의 DB를 테스트 DB로 쓰지 않기 위해)
SELECT EXISTS (
  SELECT 1 FROM pg_database d JOIN pg_roles r ON r.oid = d.datdba
   WHERE d.datname = :'db' AND r.rolname <> :'role'
) AS bad_owner \gset
\if :bad_owner
  DO $$ BEGIN RAISE EXCEPTION '같은 이름의 DB가 다른 계정 소유로 이미 있습니다. 다른 -DbName을 쓰세요.'; END $$;
\endif

SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'role') AS role_exists \gset
\if :role_exists
  \if :reset_pw
    SELECT format('ALTER ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD %L',
                  :'role', :'test_pw') \gexec
    \echo 기존 테스트 계정의 비밀번호를 .env.test 값으로 맞췄습니다.
  \else
    \echo 테스트 계정이 이미 있어 그대로 둡니다. (.env.test 비밀번호가 다르면 -ResetPassword로 다시 실행)
  \endif
\else
  SELECT format('CREATE ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD %L',
                :'role', :'test_pw') \gexec
  \echo 테스트 계정을 만들었습니다.
\endif

SELECT NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'db') AS need_db \gset
\if :need_db
  SELECT format('CREATE DATABASE %I OWNER %I ENCODING %L TEMPLATE template0', :'db', :'role', 'UTF8') \gexec
  \echo 테스트 DB를 만들었습니다.
\else
  \echo 테스트 DB가 이미 있어 그대로 둡니다.
\endif

-- 테스트 DB에는 테스트 계정만 접속한다
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', :'db') \gexec
SELECT format('GRANT CONNECT, TEMPORARY ON DATABASE %I TO %I', :'db', :'role') \gexec

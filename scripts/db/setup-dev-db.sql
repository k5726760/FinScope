-- 개발 전용 DB·계정 생성. setup-dev-db.ps1이 psql 변수(db, role, reset_pw)로 이름을 넘긴다.
-- 새 DB·계정만 만들고 권한을 준다. 다른 DB(scargo 등)와 그 계정·권한은 건드리지 않는다.
\encoding UTF8
\set ON_ERROR_STOP on
\getenv dev_pw DEV_DB_PASSWORD

SELECT EXISTS (
  SELECT 1 FROM pg_database d JOIN pg_roles r ON r.oid = d.datdba
   WHERE d.datname = :'db' AND r.rolname <> :'role'
) AS bad_owner \gset
\if :bad_owner
  DO $$ BEGIN RAISE EXCEPTION 'database exists with a different owner; choose another -DbName'; END $$;
\endif

SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'role') AS role_exists \gset
\if :role_exists
  \if :reset_pw
    SELECT format('ALTER ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD %L',
                  :'role', :'dev_pw') \gexec
    \echo dev role password reset to the value in .env
  \else
    \echo dev role already exists; left unchanged (use -ResetPassword if .env password differs)
  \endif
\else
  SELECT format('CREATE ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD %L',
                :'role', :'dev_pw') \gexec
  \echo dev role created
\endif

SELECT NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'db') AS need_db \gset
\if :need_db
  SELECT format('CREATE DATABASE %I OWNER %I ENCODING %L TEMPLATE template0', :'db', :'role', 'UTF8') \gexec
  \echo dev database created
\else
  \echo dev database already exists; left unchanged
\endif

-- 개발 DB에는 개발 계정만 접속한다 (테스트 계정 soloproject_test 포함 PUBLIC 접속 차단)
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', :'db') \gexec
SELECT format('GRANT CONNECT, TEMPORARY ON DATABASE %I TO %I', :'db', :'role') \gexec

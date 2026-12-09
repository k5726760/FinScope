-- 수동 Swagger 검증 전용 DB·계정 생성 (AGENTS §9.4 수동 검증 DB 분리, 2026-12-08 준비).
-- setup-manual-db.ps1이 psql 변수(db, role, reset_pw)와 환경 변수 MANUAL_DB_PASSWORD로 값을 넘긴다. 비밀번호는 출력하지 않는다.
-- 원칙: 이미 있는 DB·계정·데이터는 지우거나 초기화하지 않는다(DROP 없음). 다른 DB(postgres, scargo, soloproject,
--       soloproject_test 등)의 권한은 바꾸지 않는다. 확인에 실패하면 멈추고, 그때까지 만든 것과 남은 조치를 출력한다.
\encoding UTF8
\set ON_ERROR_STOP on
\getenv manual_pw MANUAL_DB_PASSWORD

-- 0. 사전 확인 -----------------------------------------------------------------
-- 같은 이름의 DB가 다른 소유자로 이미 있으면 중단 (남의 DB를 수동 검증 DB로 쓰지 않는다)
SELECT EXISTS (
  SELECT 1 FROM pg_database d JOIN pg_roles r ON r.oid = d.datdba
   WHERE d.datname = :'db' AND r.rolname <> :'role'
) AS bad_owner \gset
\if :bad_owner
  DO $$ BEGIN RAISE EXCEPTION '같은 이름의 DB가 다른 계정 소유로 이미 있습니다. 아무것도 만들지 않았습니다.'; END $$;
\endif

-- 같은 이름의 계정이 이미 있으면 속성·멤버십을 확인만 한다(바꾸지 않음). 위험한 속성이 있으면 중단
SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'role') AS role_exists \gset
\if :role_exists
  SELECT (r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls OR NOT r.rolcanlogin)
         AS bad_attrs FROM pg_roles r WHERE r.rolname = :'role' \gset
  \if :bad_attrs
    DO $$ BEGIN RAISE EXCEPTION '기존 수동 검증 계정의 속성이 정책(LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS)과 다릅니다. 바꾸지 않고 중단합니다.'; END $$;
  \endif
  \if :reset_pw
    SELECT format('ALTER ROLE %I WITH PASSWORD %L', :'role', :'manual_pw') \gexec
    \echo 기존 수동 검증 계정의 비밀번호를 새 .env.manual 값으로 맞췄습니다.
  \else
    \echo 수동 검증 계정이 이미 있어 그대로 둡니다. (.env.manual이 없으면 -ResetPassword로 다시 실행)
  \endif
\else
  SELECT format('CREATE ROLE %I WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD %L',
                :'role', :'manual_pw') \gexec
  \echo 수동 검증 계정을 만들었습니다.
\endif

-- 역할 상속 차단: 수동 계정은 다른 역할의 멤버가 아니고, 다른 역할도 수동 계정의 멤버가 아니어야 한다
SELECT EXISTS (
  SELECT 1 FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.member OR r.oid = m.roleid
   WHERE r.rolname = :'role'
) AS has_membership \gset
\if :has_membership
  DO $$ BEGIN RAISE EXCEPTION '수동 검증 계정에 역할 멤버십이 있습니다(상속 권한 위험). DB는 만들지 않았습니다. 계정 상태를 확인하세요.'; END $$;
\endif

-- 1. DB 생성 ----------------------------------------------------------------------
SELECT NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'db') AS need_db \gset
\if :need_db
  SELECT format('CREATE DATABASE %I OWNER %I ENCODING %L TEMPLATE template0', :'db', :'role', 'UTF8') \gexec
  \echo 수동 검증 DB를 만들었습니다.
\else
  \echo 수동 검증 DB가 이미 있어 그대로 둡니다(데이터 유지).
\endif

-- 2. 수동 검증 DB에는 수동 계정만 접속 (이 DB의 권한만 바꾼다) ----------------------
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', :'db') \gexec
SELECT format('GRANT CONNECT, TEMPORARY ON DATABASE %I TO %I', :'db', :'role') \gexec

-- 3. 실제 유효 권한 확인 (PUBLIC·직접 GRANT·역할 상속·소유권 모두 반영하는 has_database_privilege) -------------
\echo '--- 계정별 CONNECT 유효 권한 (t = 접속 가능) ---'
SELECT d.datname,
       has_database_privilege(:'role', d.datname, 'CONNECT') AS manual_can_connect,
       CASE WHEN EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'soloproject_test')
            THEN has_database_privilege('soloproject_test', d.datname, 'CONNECT') END AS test_can_connect
  FROM pg_database d WHERE NOT d.datistemplate ORDER BY d.datname;

-- 교차 접속이 가능하면 중단(이 경우 권한을 임의로 바꾸지 않고 보고한다)
SELECT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'soloproject_test')
       AND has_database_privilege(:'role', 'soloproject_test', 'CONNECT') AS manual_reaches_test \gset
\if :manual_reaches_test
  DO $$ BEGIN RAISE EXCEPTION '수동 검증 계정이 soloproject_test에 접속할 수 있습니다. 권한을 바꾸지 않고 중단합니다(부분 생성 상태: 계정·DB가 생겼을 수 있음).'; END $$;
\endif
SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'soloproject_test')
       AND has_database_privilege('soloproject_test', :'db', 'CONNECT') AS test_reaches_manual \gset
\if :test_reaches_manual
  DO $$ BEGIN RAISE EXCEPTION '자동 테스트 계정이 수동 검증 DB에 접속할 수 있습니다. 중단합니다(부분 생성 상태: 계정·DB가 생겼을 수 있음).'; END $$;
\endif
SELECT coalesce(bool_or(has_database_privilege(:'role', d.datname, 'CONNECT')), false) AS manual_other
  FROM pg_database d WHERE d.datname NOT IN (:'db', 'postgres') AND NOT d.datistemplate \gset
\if :manual_other
  \echo '경고: 수동 검증 계정이 위 표에서 t인 다른 DB에 접속할 수 있습니다(그 DB의 PUBLIC 권한). 이 스크립트는 다른 DB 권한을 바꾸지 않으므로 보고 후 별도 승인으로 처리합니다.'
\endif

SELECT r.rolname, r.rolcanlogin, r.rolsuper, r.rolcreatedb, r.rolcreaterole, r.rolreplication, r.rolbypassrls
  FROM pg_roles r WHERE r.rolname = :'role';
\echo 완료: 수동 검증 DB·계정 확인을 마쳤습니다.

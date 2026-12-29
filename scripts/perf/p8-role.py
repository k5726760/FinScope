"""soloproject_manual 계정과 빈 DB를 p8-perf에 만든다. 비밀번호는 표준 입력으로만 넘기고 출력하지 않는다."""
import pathlib, subprocess
S = pathlib.Path(r"D:\soloProject-verify\p8-perf\secrets")
pw = dict(l.split("=", 1) for l in (S / "manual.env").read_text().split() if "=" in l)["MANUAL_DB_PASSWORD"]
sql = f"""SET log_min_error_statement = panic; SET log_statement = none;
CREATE ROLE soloproject_manual LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD '{pw}';
CREATE DATABASE soloproject_manual OWNER soloproject_manual TEMPLATE template0 ENCODING 'UTF8' LOCALE 'Korean_Korea.949';
REVOKE ALL ON DATABASE soloproject_manual FROM PUBLIC;
\\c soloproject_manual
CREATE EXTENSION pg_stat_statements;
GRANT pg_read_all_settings, pg_read_all_stats, pg_monitor TO soloproject_manual;
"""
r = subprocess.run([r"C:\Program Files\PostgreSQL\16\bin\psql.exe", "-X", "-w", "-q", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-p", "5433",
                    "-U", "p8_admin", "-d", "postgres"], input=sql.encode(), capture_output=True)
print("종료 코드", r.returncode, "" if r.returncode == 0 else "오류 있음(문장은 표시하지 않음)")
raise SystemExit(r.returncode)

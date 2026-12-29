#!/usr/bin/env bash
# p8-perf에 soloproject_manual 계정으로 접속한다(비밀번호는 전용 폴더의 파일에서 읽음).
export PGPASSFILE='D:\soloProject-verify\p8-perf\secrets\pgpass.conf' PGCLIENTENCODING=UTF8
exec "/c/Program Files/PostgreSQL/16/bin/psql.exe" -X -w -h 127.0.0.1 -p 5433 -U soloproject_manual -d soloproject_manual "$@"

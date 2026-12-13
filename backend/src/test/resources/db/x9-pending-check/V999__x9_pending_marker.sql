-- PX X9 테스트 전용 표식: 비상 점검 해제 명령이 "대기 마이그레이션이 있으면 중단"하는지 확인할 때만 위치로 넘긴다.
-- 명령은 migrate하지 않으므로 이 파일은 어떤 DB에도 적용되지 않는다. 운영 Flyway 위치(classpath:db/migration)에 없다.
SELECT 1;

# Flyway 마이그레이션

- `V1__init.sql`부터 추가한다 (SCHEMA §0). P1에서 작성한다.
- 검증은 `FlywayMigrationTest`가 테스트 전용 DB에서 한다 (AGENTS §9.4). Gradle `flywayValidate`는 쓰지 않는다.

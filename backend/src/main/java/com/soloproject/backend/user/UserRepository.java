package com.soloproject.backend.user;

import java.time.Instant;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserRepository extends JpaRepository<User, Long> {

    /**
     * 이메일(대소문자 무시)이 없을 때만 가입시킨다. 0이면 이미 있는 이메일이다.
     * 유니크 충돌을 예외로 잡지 않고 ON CONFLICT DO NOTHING + 건수로 판단한다 (AGENTS §2).
     * 같은 이메일로 동시에 가입하면 두 번째 INSERT는 첫 트랜잭션이 끝날 때까지 기다린 뒤 0건이 된다.
     * PY Y1: 선택 닉네임(검증·정규화를 마친 값, 없으면 NULL)을 같은 INSERT로 넣는다. profile_version은 기본값 0이다(가입 때 닉네임을 넣어도 0).
     */
    @Modifying
    @Query(nativeQuery = true, value = """
            INSERT INTO users (email, password_hash, role, nickname)
            VALUES (:email, :passwordHash, 'ROLE_USER', :nickname)
            ON CONFLICT ((lower(email))) DO NOTHING
            """)
    int insertIfEmailAvailable(@Param("email") String email, @Param("passwordHash") String passwordHash,
                               @Param("nickname") String nickname);

    /**
     * uq_users_email_lower 인덱스를 타도록 lower(email)로 찾는다.
     * 로그인은 이 한 번의 SELECT로 id·password_hash·token_version을 함께 읽고, 검증 뒤 버전을 다시 읽지 않는다(SPEC §10.1 로그인 경쟁 방지).
     */
    @Query(nativeQuery = true, value = "SELECT * FROM users WHERE lower(email) = lower(:email)")
    Optional<User> findByEmailIgnoringCase(@Param("email") String email);

    // ------------------------------------------------------------------ 인증 상태 (PX X1, SPEC §10.1)

    /**
     * 요청당 인증 조회: users PK로 역할·token_version·이메일 인증 시각만 읽는다. 잠금·캐시 없음(일반 SELECT 1회).
     * 엔티티를 영속성 컨텍스트에 올리지 않도록 생성자 표현식으로 읽는다.
     */
    @Query("SELECT new com.soloproject.backend.user.AuthUserState(u.id, u.role, u.tokenVersion, u.emailVerifiedAt) "
            + "FROM User u WHERE u.id = :id")
    Optional<AuthUserState> findAuthState(@Param("id") long id);

    /**
     * 계정 트랜잭션(모든 기기 로그아웃 등)의 ① users 잠금: FOR NO KEY UPDATE (AGENTS §2 PX 계정·역할 트랜잭션).
     * FOR UPDATE로 잠그지 않는다(FOR KEY SHARE 승격 교착). 같은 트랜잭션의 첫 문장은 lock_timeout 설정이다.
     */
    @Query(nativeQuery = true, value = "SELECT id FROM users WHERE id = :id FOR NO KEY UPDATE")
    Optional<Long> lockForAccountUpdate(@Param("id") long id);

    /** 인증 버전 +1 (모든 기기 로그아웃). 분석 버전·Outbox와 무관하다. 호출자는 반환값이 1인지 확인한다 */
    @Modifying
    @Query(nativeQuery = true, value = "UPDATE users SET token_version = token_version + 1 WHERE id = :id")
    int incrementTokenVersion(@Param("id") long id);

    // ------------------------------------------------------------------ 비밀번호 변경 (PX X3, SPEC §10.4 R10·§10.1)

    /**
     * 비밀번호 변경의 현재 해시 조회: 잠그지 않는 SELECT 1회(트랜잭션 밖에서 BCrypt 비교에 쓴다). 사용자가 없으면 빈 값.
     * 로그인 조회({@link #findByEmailIgnoringCase})와 요청당 인증 조회({@link #findAuthState})는 바꾸지 않는다.
     */
    @Query(nativeQuery = true, value = "SELECT password_hash FROM users WHERE id = :id")
    Optional<String> findPasswordHash(@Param("id") long id);

    /** PY Y3 회원 탈퇴의 트랜잭션 밖 확인값 (설계 §7.1 3단계) */
    interface WithdrawalState {
        String getPasswordHash();

        long getTokenVersion();
    }

    /**
     * PY Y3 회원 탈퇴: 잠그지 않는 SELECT 1회로 해시와 {@code token_version}을 함께 읽는다(트랜잭션 밖에서 JWT {@code ver} 확인과 BCrypt 비교에
     * 쓴다). 사용자가 없으면 빈 값(401). 잠금 뒤 같은 값인지 쓰기 트랜잭션이 다시 확인한다.
     */
    @Query(nativeQuery = true, value = "SELECT password_hash AS passwordHash, token_version AS tokenVersion FROM users WHERE id = :id")
    Optional<WithdrawalState> findWithdrawalState(@Param("id") long id);

    /**
     * users 잠금 뒤, 해시가 트랜잭션 밖에서 읽은 값과 아직 같을 때만 새 해시와 {@code token_version + 1}을 <b>한 문장</b>으로 쓴다
     * (SPEC §10.1 "password_hash를 바꾸는 UPDATE는 같은 문장에서 token_version을 올린다"). 버전은 읽은 값이 아니라 현재 컬럼 값에 +1이므로
     * 모든 기기 로그아웃이 올린 버전을 덮어쓰지 않는다. 0이면 다른 요청이 먼저 해시를 바꿨다(409). 엔티티를 읽지 않는 네이티브 UPDATE라
     * 영속성 컨텍스트의 오래된 엔티티가 덮어쓸 일이 없다(쓰기 트랜잭션은 users를 id로만 잠근다). 분석 버전·Outbox와 무관하다.
     */
    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE users
            SET password_hash = :newHash,
                token_version = token_version + 1
            WHERE id = :id
              AND password_hash = :expectedHash
            """)
    int updatePasswordIfUnchanged(@Param("id") long id, @Param("expectedHash") String expectedHash,
                                  @Param("newHash") String newHash);

    /**
     * 비밀번호 재설정 확인 (PX X4, SPEC §10.4 R11·R13): users 잠금과 재설정 토큰 소비 뒤, 새 해시·{@code token_version + 1}·이메일 인증 시각을
     * <b>한 문장</b>으로 쓴다(SPEC §10.1). 버전은 현재 컬럼 값에 +1이라 모든 기기 로그아웃의 증가를 덮어쓰지 않는다. 이메일 인증 시각은 NULL일 때만
     * {@code :now}로 채우고 이미 있는 값은 그대로 둔다(인증 완료 자체는 버전을 더 올리지 않는다). 토큰 소비가 권한 확인이므로 X3의 해시 조건은
     * 두지 않는다(같은 비밀번호로 재설정해도 허용, 2026-12-10 사용자 확정). 분석 버전·Outbox와 무관하다.
     *
     * @return 갱신한 행 수 (호출자는 정확히 1인지 확인한다)
     */
    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE users
            SET password_hash = :newHash,
                token_version = token_version + 1,
                email_verified_at = COALESCE(email_verified_at, :now)
            WHERE id = :id
            """)
    int resetPassword(@Param("id") long id, @Param("newHash") String newHash, @Param("now") Instant now);

    /** 재설정 성공 안내 메일의 수신 주소 (PX X4). users 잠금 뒤 같은 트랜잭션에서 읽는다. 값은 로그에 남기지 않는다 */
    /**
     * 이메일 인증 확인 (PX X5, SPEC §10.4 R12): users 잠금과 인증 토큰 소비 뒤, 인증 시각이 NULL일 때만 {@code :now}로 채운다. 이미 인증된
     * 사용자(재설정 R13 등)의 기존 시각은 덮어쓰지 않는다. {@code token_version}·비밀번호·분석 버전·Outbox와 무관하다(SPEC §10.1).
     *
     * @return 갱신한 행 수 (호출자는 정확히 1인지 확인한다. 이미 인증돼 값이 그대로여도 1이다)
     */
    @Modifying
    @Query(nativeQuery = true, value = "UPDATE users SET email_verified_at = COALESCE(email_verified_at, :now) WHERE id = :id")
    int markEmailVerified(@Param("id") long id, @Param("now") Instant now);

    @Query(nativeQuery = true, value = "SELECT email FROM users WHERE id = :id")
    Optional<String> findEmail(@Param("id") long id);

    // ------------------------------------------------------------------ 닉네임 (PY Y1, SPEC §11.2, AGENTS §2 닉네임 트랜잭션)

    /** 닉네임 수정 트랜잭션에서 users 잠금 뒤 읽는 현재 닉네임·프로필 버전 */
    interface ProfileState {
        String getNickname();

        long getProfileVersion();
    }

    @Query(nativeQuery = true, value = "SELECT nickname AS nickname, profile_version AS profileVersion FROM users WHERE id = :id")
    Optional<ProfileState> findProfileState(@Param("id") long id);

    /**
     * 닉네임 변경과 {@code profile_version + 1}을 한 문장으로 쓴다(값이 실제로 바뀔 때만 호출). token_version·ledger_version·analysis_version을
     * 바꾸지 않고 Outbox 이벤트를 만들지 않는다. 호출자는 반환값이 1인지 확인한다.
     */
    @Modifying
    @Query(nativeQuery = true, value = "UPDATE users SET nickname = :nickname, profile_version = profile_version + 1 WHERE id = :id")
    int updateNickname(@Param("id") long id, @Param("nickname") String nickname);

    // ------------------------------------------------------------------ 프로필 사진 (PY Y2, SPEC §11.3)

    /** 프로필 사진 트랜잭션에서 잠근 뒤 읽는 값. 키는 서비스 안에서만 쓰고 응답·로그에 내보내지 않는다 */
    interface ProfileImageState {
        String getProfileImageKey();

        long getProfileVersion();
    }

    @Query(nativeQuery = true, value = "SELECT profile_image_key AS profileImageKey, profile_version AS profileVersion FROM users WHERE id = :id")
    Optional<ProfileImageState> findProfileImageState(@Param("id") long id);

    /**
     * 사진 키·변경 시각과 {@code profile_version + 1}을 한 문장으로 쓴다(등록·변경은 새 키와 시각, 삭제는 둘 다 NULL). 값이 실제로 바뀔 때만 호출한다.
     * token_version·ledger_version·analysis_version을 바꾸지 않고 Outbox 이벤트를 만들지 않는다. 호출자는 반환값이 1인지 확인한다.
     */
    @Modifying
    @Query(nativeQuery = true, value = "UPDATE users SET profile_image_key = :imageKey, profile_image_updated_at = :updatedAt, "
            + "profile_version = profile_version + 1 WHERE id = :id")
    int updateProfileImage(@Param("id") long id, @Param("imageKey") String imageKey, @Param("updatedAt") Instant updatedAt);

    /** 고아 정리의 삭제 직전 재확인 (설계 §8.3 조건 3): 이 이름을 참조하는 사용자가 있는가 */
    @Query(nativeQuery = true, value = "SELECT EXISTS(SELECT 1 FROM users WHERE profile_image_key = :name)")
    boolean profileImageKeyReferenced(@Param("name") String name);

    // ------------------------------------------------------------------ 잠금 순서 ① users (SPEC §3.0, AGENTS §2)
    // 트랜잭션 시작 직후 네이티브 쿼리로 바로 잠근다. 버전 증가는 실제 변경이 확정된 뒤 같은 트랜잭션 끝에서 한다.

    /**
     * 버전(일반 컬럼)을 올릴 수 있는 트랜잭션: <b>FOR NO KEY UPDATE</b> (2026-11-25 변경, AGENTS §2, SPEC §3.0).
     * <ul>
     *   <li>⓪ idempotency_keys·import_batches INSERT의 FK 확인이 이 users 행에 FOR KEY SHARE를 건다. FOR UPDATE로 승격하면
     *       같은 사용자의 두 요청이 서로의 KEY SHARE를 기다리는 교착이 생겼다(P3에서 재현, 3건 동시 × 10회 중 19건 500).</li>
     *   <li>FOR NO KEY UPDATE는 FOR KEY SHARE와 충돌하지 않고, FOR NO KEY UPDATE·FOR SHARE·FOR UPDATE와는 충돌한다.
     *       그래서 버전을 올리는 트랜잭션끼리는 여전히 하나씩 실행되고(직렬화), 프로필 트랜잭션(FOR SHARE)과도 배타적이다.</li>
     *   <li>users의 키(id)를 바꾸는 경로는 없다. ledger_version UPDATE 자체도 PostgreSQL이 FOR NO KEY UPDATE로 잠근다.</li>
     * </ul>
     */
    @Query(nativeQuery = true, value = "SELECT id FROM users WHERE id = :id FOR NO KEY UPDATE")
    Optional<Long> lockForLedgerUpdate(@Param("id") long id);

    /** 읽기만 하는 트랜잭션(프로필 생성·수정): FOR SHARE */
    @Query(nativeQuery = true, value = "SELECT id FROM users WHERE id = :id FOR SHARE")
    Optional<Long> lockForShare(@Param("id") long id);

    /** 원장 버전 +1 (값이 실제로 바뀐 경우에만 호출) */
    @Modifying
    @Query(nativeQuery = true, value = "UPDATE users SET ledger_version = ledger_version + 1 WHERE id = :id")
    int incrementLedgerVersion(@Param("id") long id);

    @Query(nativeQuery = true, value = "SELECT ledger_version FROM users WHERE id = :id")
    long ledgerVersion(@Param("id") long id);

    /**
     * 이상 판정 결과 버전 +1 (P5 5-5 K1). ANOMALY 저장에서 판정 필드가 실제로 바뀐 행이 있을 때만, users를 잠근 뒤 이벤트당 1회 부른다.
     * 호출자는 반환값이 1인지 확인한다.
     */
    @Modifying
    @Query(nativeQuery = true, value = "UPDATE users SET analysis_version = analysis_version + 1 WHERE id = :id")
    int incrementAnalysisVersion(@Param("id") long id);

    @Query(nativeQuery = true, value = "SELECT analysis_version FROM users WHERE id = :id")
    long analysisVersion(@Param("id") long id);
}

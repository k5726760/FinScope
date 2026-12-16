package com.soloproject.backend.user;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * users 테이블 (SCHEMA §1). 컬럼 이름은 @Column으로 명시한다 (AGENTS §1.3).
 * 행 생성은 {@link UserRepository#insertIfEmailAvailable}(ON CONFLICT)로만 한다.
 * 버전 카운터(ledger_version, analysis_version)는 P2 이후 잠금 순서 규칙에 따라 네이티브 쿼리로만 바꾼다.
 * 인증 상태(token_version, email_verified_at, V7·PX X1)도 엔티티로는 쓰지 않는다. token_version은 인증 전용 카운터이며
 * 분석 근거 버전이 아니다(SPEC §10.1).
 * PY Y1(V14): 닉네임·profile_version도 읽기 전용이다. 쓰기는 {@link UserRepository#updateNickname}(네이티브)로만 한다.
 */
@Entity
@Table(name = "users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "email", nullable = false, length = 100)
    private String email;

    @Column(name = "password_hash", nullable = false, length = 255)
    private String passwordHash;

    @Column(name = "role", nullable = false, length = 20)
    private String role;

    @Column(name = "ledger_version", nullable = false, insertable = false, updatable = false)
    private long ledgerVersion;

    @Column(name = "analysis_version", nullable = false, insertable = false, updatable = false)
    private long analysisVersion;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    /** JWT ver 클레임과 비교한다 (V7, SPEC §10.1). 로그인은 password_hash와 같은 SELECT로 이 값을 읽는다 */
    @Column(name = "token_version", nullable = false, insertable = false, updatable = false)
    private long tokenVersion;

    /** 이메일 인증 완료 시각. NULL = 미인증 (V7) */
    @Column(name = "email_verified_at", insertable = false, updatable = false)
    private Instant emailVerifiedAt;

    /** 표시용 닉네임 (V14, PY Y1). NULL = 미등록. 식별·권한 판정에 쓰지 않는다 */
    @Column(name = "nickname", length = 12, insertable = false, updatable = false)
    private String nickname;

    /** 프로필 버전 (V14, PY Y1). GET /api/v1/me의 ETag. token_version·분석 버전과 별개 */
    @Column(name = "profile_version", nullable = false, insertable = false, updatable = false)
    private long profileVersion;

    /** 프로필 사진 저장 키 (V15, PY Y2). 서버 생성 소문자 UUID + .jpg. NULL = 미등록. 응답·로그에 내보내지 않는다 */
    @Column(name = "profile_image_key", length = 40, insertable = false, updatable = false)
    private String profileImageKey;

    /** 프로필 사진 마지막 등록·변경 시각 (V15, PY Y2). 키와 함께 NULL */
    @Column(name = "profile_image_updated_at", insertable = false, updatable = false)
    private Instant profileImageUpdatedAt;

    protected User() {
    }

    public Long getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public String getRole() {
        return role;
    }

    public long getLedgerVersion() {
        return ledgerVersion;
    }

    public long getAnalysisVersion() {
        return analysisVersion;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public long getTokenVersion() {
        return tokenVersion;
    }

    public Instant getEmailVerifiedAt() {
        return emailVerifiedAt;
    }

    public String getNickname() {
        return nickname;
    }

    public long getProfileVersion() {
        return profileVersion;
    }

    public String getProfileImageKey() {
        return profileImageKey;
    }

    public Instant getProfileImageUpdatedAt() {
        return profileImageUpdatedAt;
    }
}

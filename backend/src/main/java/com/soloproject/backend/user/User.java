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
}

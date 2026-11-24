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
}

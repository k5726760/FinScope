package com.soloproject.backend.account;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 계정 일회용 토큰 공통 처리 (PX X2, SPEC §10.2). 업무 API(비밀번호 재설정 X4·이메일 인증 X5)는 이 서비스를 자기 계정 트랜잭션 안에서 부른다.
 * <p>
 * <b>트랜잭션 계약:</b> 모든 메서드는 이미 열린 트랜잭션 안에서만 동작한다({@link Propagation#MANDATORY} + 직접 확인). MANDATORY는
 * 트랜잭션이 있다는 것만 보장하며 users 행 잠금을 보장하지 않는다. 호출자는 같은 트랜잭션에서 다음 순서를 지킨다(AGENTS §2):
 * <ol>
 *   <li>{@code AccountLockTimeout.apply()} — 첫 문장 {@code SET LOCAL lock_timeout = '5s'}</li>
 *   <li>(소비만) {@link #findCandidateUserId} — 잠그지 않는 조회로 대상 사용자 후보를 얻는다</li>
 *   <li>① {@code UserRepository.lockForAccountUpdate(userId)} — users {@code FOR NO KEY UPDATE}</li>
 *   <li>④ {@link #issue} 또는 {@link #consume} — 토큰 상태 변경 (consume은 잠금 뒤 조건을 다시 확인한다)</li>
 *   <li>호출 측 사용자 상태 변경 → 같은 트랜잭션 커밋. 뒤 단계가 실패하면 토큰 소비·발급도 함께 롤백된다</li>
 * </ol>
 * 컨트롤러는 이 트랜잭션을 {@code AccountLockTimeout.run}으로 감싸 55P03만 503 RESOURCE_BUSY로 바꾼다.
 * 소비 실패를 HTTP 오류({@code 400 INVALID_TOKEN})로 바꾸는 일은 X4·X5가 한다(X2는 ErrorCode에 넣지 않는다).
 * 시각은 앱 {@link Clock}에서 얻고 DB 정밀도(마이크로초)로 자른다.
 */
@Service
public class AccountTokenService {

    private final AccountTokenRepository tokens;
    private final AccountTokenCodec codec;
    private final Clock clock;

    public AccountTokenService(AccountTokenRepository tokens, AccountTokenCodec codec, Clock clock) {
        this.tokens = tokens;
        this.codec = codec;
        this.clock = clock;
    }

    /**
     * 같은 목적의 미소비 토큰을 폐기하고 새 토큰을 발급한다. 호출자는 이미 users 행을 {@code FOR NO KEY UPDATE}로 잠갔어야 한다.
     * 반환한 원문은 커밋 후 메일 본문을 만들 때까지만 메모리에 둔다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public IssuedAccountToken issue(long userId, AccountTokenPurpose purpose) {
        requireTransaction();
        Instant now = now();
        tokens.revokeActive(userId, purpose, now);
        String raw = codec.newRawToken();
        Instant expiresAt = now.plus(purpose.validity());
        long id = tokens.insert(userId, purpose, AccountTokenCodec.hash(raw), now, expiresAt);
        return new IssuedAccountToken(id, purpose, raw, expiresAt);
    }

    /**
     * 잠그지 않는 조회: 원문이 가리키는, 지금 쓸 수 있어 보이는 토큰의 사용자 id. users를 먼저 잠그기 위한 후보이며 소비 가능을 뜻하지 않는다.
     * 빈 값이면 호출자는 users를 잠그지 않고 실패로 처리할 수 있다(이유는 구분하지 않는다).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Long> findCandidateUserId(String rawToken, AccountTokenPurpose purpose) {
        requireTransaction();
        if (rawToken == null || rawToken.isEmpty()) {
            return Optional.empty();
        }
        return tokens.findActiveUserId(AccountTokenCodec.hash(rawToken), purpose, now());
    }

    /**
     * users 잠금 뒤 조건부 소비. 해시·목적·사용자·미사용·미폐기·{@code expires_at > now}를 다시 확인하고 {@code used_at = now}로 바꾼다.
     *
     * @return 소비한 토큰 id. 빈 값이면 소비 실패(만료·사용 완료·폐기·위조·목적 불일치·다른 사용자, 구분 없음)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Long> consume(long lockedUserId, String rawToken, AccountTokenPurpose purpose) {
        requireTransaction();
        if (rawToken == null || rawToken.isEmpty()) {
            return Optional.empty();
        }
        return tokens.consume(AccountTokenCodec.hash(rawToken), purpose, lockedUserId, now());
    }

    /**
     * 같은 사용자·목적의 미사용·미폐기 토큰(만료됐어도 사용·폐기 전이면 포함)을 폐기한다(PX X3 비밀번호 변경: {@code PASSWORD_RESET}만).
     * 이미 사용·폐기된 토큰의 기록은 바꾸지 않는다. 호출자는 이미 users 행을 {@code FOR NO KEY UPDATE}로 잠갔어야 하며, 호출자의 다른 변경과
     * 같은 트랜잭션에서 함께 커밋·롤백된다.
     *
     * @return 폐기한 행 수 (부분 UNIQUE상 0 또는 1)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int revokeUnused(long userId, AccountTokenPurpose purpose) {
        requireTransaction();
        return tokens.revokeActive(userId, purpose, now());
    }

    /**
     * 최근 {@code window} 안에 발급한 같은 목적의 토큰 수 (PX X4 재설정 요청 계정 한도, SPEC §10.3). {@code created_at > now - window}이므로
     * 정확히 {@code window} 전에 발급한 토큰은 세지 않는다. 사용·폐기·만료된 토큰도 발급 이력이므로 센다. 호출자는 이미 users 행을
     * {@code FOR NO KEY UPDATE}로 잠갔어야 하며(MANDATORY는 잠금을 증명하지 않는다), 같은 잠금 아래에서 {@link #issue}까지 마친다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int countIssuedWithin(long userId, AccountTokenPurpose purpose, Duration window) {
        requireTransaction();
        return tokens.countCreatedAfter(userId, purpose, now().minus(window));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** 프록시를 거치지 않은 호출(직접 생성·내부 호출)도 트랜잭션 밖이면 거부한다 */
    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("account token operations must run inside the caller's account transaction");
        }
    }
}

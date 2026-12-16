package com.soloproject.backend.global.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import com.soloproject.backend.global.error.ErrorResponse;
import com.soloproject.backend.global.error.ErrorResponseFactory;
import com.soloproject.backend.global.security.AuthenticatedUserToken;

/**
 * 단위 테스트 (PY Y3, SPEC §11.4, 설계 §7.3·§10.3): 23503 → 401 변환의 네 조건을 하나씩 깨뜨리면 모두 500(기존)이고, 네 조건이 모두 맞을 때만
 * 401이다. 재확인 조회 실패는 500(인증 우회 없음). DB·Spring 컨텍스트 없이 가짜 드라이버 예외와 목 JdbcTemplate을 쓴다. 허용 목록이 실제
 * {@code pg_constraint}와 같은지는 {@code WithdrawalForeignKeyY3IntegrationTest}가 확인한다.
 */
class WithdrawnUserForeignKeyResolverY3UnitTest {

    private static final Instant NOW = Instant.parse("2026-12-16T01:00:00Z");

    /** PostgreSQL 드라이버 예외 모양(getServerErrorMessage().getConstraint())만 흉내 낸 가짜 */
    public static final class FakePgException extends SQLException {
        private static final long serialVersionUID = 1L;
        private final transient FakeServerMessage server;

        public FakePgException(String sqlState, String constraint) {
            super("fk", sqlState);
            this.server = constraint == null ? null : new FakeServerMessage(constraint);
        }

        public FakeServerMessage getServerErrorMessage() {
            return server;
        }
    }

    public static final class FakeServerMessage {
        private final String constraint;

        FakeServerMessage(String constraint) {
            this.constraint = constraint;
        }

        public String getConstraint() {
            return constraint;
        }
    }

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
    private final WithdrawnUserForeignKeyResolver resolver;

    WithdrawnUserForeignKeyResolverY3UnitTest() {
        when(tm.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        resolver = new WithdrawnUserForeignKeyResolver(jdbc, tm);
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(String sub) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "HS256").subject(sub).claim("ver", 0L)
                .issuedAt(NOW).expiresAt(NOW.plusSeconds(3600)).build();
        SecurityContextHolder.getContext().setAuthentication(
                new AuthenticatedUserToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_USER")), sub, false));
    }

    private static DataIntegrityViolationException fk(String sqlState, String constraint) {
        return new DataIntegrityViolationException("x", new RuntimeException(new FakePgException(sqlState, constraint)));
    }

    private void userExists(boolean exists) {
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(7L))).thenReturn(exists);
    }

    @Test
    void allFourConditionsMapTo401() {
        authenticate("7");
        userExists(false);
        assertThat(resolver.isWithdrawnUserViolation(fk("23503", "transactions_user_id_fkey"))).isTrue();
        assertThat(resolver.isWithdrawnUserViolation(fk("23503", "idempotency_keys_user_id_fkey"))).isTrue();
        assertThat(resolver.isWithdrawnUserViolation(fk("23503", "import_batches_user_id_fkey"))).isTrue();
    }

    @Test
    void noAuthenticatedJwtPrincipalIsNotMapped() {
        userExists(false);
        assertThat(resolver.isWithdrawnUserViolation(fk("23503", "transactions_user_id_fkey"))).isFalse();   // 백그라운드·비인증
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("7", null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))));                                         // 다른 인증 객체
        assertThat(resolver.isWithdrawnUserViolation(fk("23503", "transactions_user_id_fkey"))).isFalse();
        verify(jdbc, never()).queryForObject(anyString(), eq(Boolean.class), any(Object[].class));
    }

    @Test
    void anotherSqlStateIsNotMapped() {
        authenticate("7");
        userExists(false);
        assertThat(resolver.isWithdrawnUserViolation(fk("23505", "transactions_user_id_fkey"))).isFalse();   // 유일 위반
        assertThat(resolver.isWithdrawnUserViolation(new DataIntegrityViolationException("no sql"))).isFalse();
    }

    @Test
    void aConstraintOutsideTheUsersAllowListOrAnUnreadableNameIsNotMapped() {
        authenticate("7");
        userExists(false);
        assertThat(resolver.isWithdrawnUserViolation(fk("23503", "transactions_refund_of_id_fkey"))).isFalse();
        assertThat(resolver.isWithdrawnUserViolation(fk("23503", "alerts_transaction_id_fkey"))).isFalse();
        assertThat(resolver.isWithdrawnUserViolation(fk("23503", null))).isFalse();
        SQLException plain = new SQLException("fk", "23503");                       // 드라이버 예외가 아님 → 이름을 못 읽음
        assertThat(resolver.isWithdrawnUserViolation(new DataIntegrityViolationException("x", plain))).isFalse();
    }

    @Test
    void anExistingUserRowMeansARealIntegrityErrorAnd500() {
        authenticate("7");
        userExists(true);
        assertThat(resolver.isWithdrawnUserViolation(fk("23503", "transactions_user_id_fkey"))).isFalse();
    }

    @Test
    void aFailedRecheckPropagatesSoTheHandlerAnswers500() {
        authenticate("7");
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(7L))).thenThrow(new DataAccessResourceFailureException("down"));
        assertThatThrownBy(() -> resolver.isWithdrawnUserViolation(fk("23503", "transactions_user_id_fkey")))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void theAllowListHoldsTheFifteenUsersForeignKeys() {
        assertThat(WithdrawnUserForeignKeyResolver.USERS_FK_CONSTRAINTS).hasSize(15)
                .allMatch(n -> n.endsWith("_fkey"));
    }

    @Test
    void theHandlerAnswers401OnlyWhenTheResolverSaysSoAndOtherwise500WithoutDetails() {
        ErrorResponseFactory factory = new ErrorResponseFactory(Clock.fixed(NOW, ZoneOffset.UTC));
        WithdrawnUserForeignKeyResolver yes = mock(WithdrawnUserForeignKeyResolver.class);
        WithdrawnUserForeignKeyResolver no = mock(WithdrawnUserForeignKeyResolver.class);
        WithdrawnUserForeignKeyResolver broken = mock(WithdrawnUserForeignKeyResolver.class);
        DataIntegrityViolationException e = fk("23503", "transactions_user_id_fkey");
        when(yes.isWithdrawnUserViolation(e)).thenReturn(true);
        when(no.isWithdrawnUserViolation(e)).thenReturn(false);
        when(broken.isWithdrawnUserViolation(e)).thenThrow(new DataAccessResourceFailureException("down"));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/me/transactions");

        ResponseEntity<ErrorResponse> unauthorized = new GlobalExceptionHandler(factory, yes).handleDataIntegrity(e, request);
        assertThat(unauthorized.getStatusCode().value()).isEqualTo(401);
        assertThat(unauthorized.getBody().code()).isEqualTo("UNAUTHORIZED");
        assertThat(unauthorized.getBody().message()).isEqualTo("로그인이 필요합니다.");

        for (GlobalExceptionHandler h : List.of(new GlobalExceptionHandler(factory, no), new GlobalExceptionHandler(factory, broken),
                new GlobalExceptionHandler(factory))) {
            ResponseEntity<ErrorResponse> r = h.handleDataIntegrity(e, request);
            assertThat(r.getStatusCode().value()).isEqualTo(500);
            assertThat(r.getBody().code()).isEqualTo("INTERNAL_ERROR");
            assertThat(r.getBody().message()).doesNotContain("fkey", "23503", "SQL");
        }
    }
}

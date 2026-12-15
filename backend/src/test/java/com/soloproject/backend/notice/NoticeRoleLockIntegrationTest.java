package com.soloproject.backend.notice;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.db.AdvisoryLockKeys;

/**
 * 통합 테스트 (PX X8 D2): 공지 변경 트랜잭션은 ROLE_CHANGE를 <b>공유</b> 모드로 먼저 잡고, 역할 변경(배타)과 줄을 선다. 잠금 관계는 pg_locks로
 * 확인하고 sleep으로 순서를 맞추지 않는다. 잡는 쪽은 실제 별도 연결·트랜잭션이다(@Transactional 롤백 방식 아님).
 * <ul>
 *   <li>공지 변경 선행: 공지 요청이 공유 잠금을 쥔 채 NOTICE_PIN을 기다리는 동안 실제 역할 변경 API가 행위자를 회수하려 하면, 회수는 배타 잠금을
 *       기다리고 공지 변경·감사가 먼저 커밋된 뒤 회수가 진행된다.</li>
 *   <li>권한 회수 선행: 역할 변경이 배타 잠금을 쥐고 행위자를 회수해 커밋하면, 공유 잠금을 기다리던 공지 요청(생성·수정·게시·삭제)은 최신 역할을
 *       읽어 403이고 아무것도 바뀌지 않는다.</li>
 *   <li>공유끼리는 막지 않는다: 다른 공유 보유자가 있어도 공지 생성이 진행된다.</li>
 * </ul>
 */
class NoticeRoleLockIntegrationTest extends NoticeApiTestSupport {

    private static final String REVOKE = "UPDATE users SET role = 'ROLE_USER', token_version = token_version + 1 WHERE id = ?";

    @Test
    void noticeChangeHoldingTheSharedLockCommitsBeforeTheRevokeProceeds() throws Exception {
        Account actor = admin("x8-actor@example.com");
        Account other = admin("x8-other@example.com");
        long id = createId(actor, "공지", false, null, null);
        Holder pin = hold("SELECT pg_advisory_xact_lock(?) IS NULL", AdvisoryLockKeys.NOTICE_PIN);
        try {
            CompletableFuture<Res> notice = CompletableFuture.supplyAsync(
                    () -> put(actor, id, "\"0\"", body("수정", "본문", false, null, null)));
            awaitWaiters(AdvisoryLockKeys.NOTICE_PIN, "ExclusiveLock", 1);
            assertThat(advisoryHolders(AdvisoryLockKeys.ROLE_CHANGE, "ShareLock")).isOne();   // 공지 요청이 공유 잠금을 쥐고 있다

            CompletableFuture<Res> revoke = CompletableFuture.supplyAsync(() -> putJson("/api/v1/admin/users/" + actor.id() + "/role",
                    json("role", "ROLE_USER"), auth(other)));
            awaitWaiters(AdvisoryLockKeys.ROLE_CHANGE, "ExclusiveLock", 1);   // 회수는 공유 잠금이 풀리길 기다린다
            assertThat(role(actor.id())).isEqualTo("ROLE_ADMIN");
            pin.release();

            Res n = notice.get(30, TimeUnit.SECONDS);
            Res r = revoke.get(30, TimeUnit.SECONDS);
            assertThat(n.status()).as(n.body()).isEqualTo(200);
            assertThat(n.json().get("title").asString()).isEqualTo("수정");
            assertThat(r.status()).as(r.body()).isEqualTo(200);
        } finally {
            pin.abandon();
        }
        assertThat(role(actor.id())).isEqualTo("ROLE_USER");
        List<Map<String, Object>> audits = audits();
        assertThat(audits.stream().map(a -> a.get("action")).toList()).containsExactly("NOTICE_CREATE", "NOTICE_UPDATE", "ROLE_REVOKE");
        assertThat(((Number) audits.get(1).get("actor_user_id")).longValue()).isEqualTo(actor.id());
        // 회수 뒤에는 기존 토큰이 401, 남은 관리자는 계속 쓸 수 있다
        assertThat(publish(actor, id, "\"1\"").status()).isEqualTo(401);
        assertThat(publish(other, id, "\"1\"").status()).isEqualTo(200);
    }

    @Test
    void revokeCommittedWhileWaitingForTheSharedLockGives403ForEveryChange() throws Exception {
        Account actor = admin("x8-actor@example.com");
        admin("x8-other@example.com");
        long draft = createId(actor, "초안", false, null, null);
        long published = createId(actor, "게시", false, null, null);
        publishNow(actor, published);
        Map<String, Object> draftBefore = row(draft);
        Map<String, Object> publishedBefore = row(published);
        long notices = noticeCount();
        long audits = auditCount();

        // 요청 종류마다: 역할 변경이 배타 잠금을 쥔 동안 요청이 공유 잠금을 기다리게 하고, 회수를 커밋한 뒤 놓는다
        String[] kinds = {"create", "put", "publish", "unpublish", "delete"};
        for (int i = 0; i < kinds.length; i++) {
            String kind = kinds[i];
            if (i > 0) {   // 회수된 행위자를 다시 관리자로(테스트 준비, token_version은 회수 때 이미 올라 기존 토큰은 401이므로 새로 로그인)
                assertThat(jdbcTemplate.update("UPDATE users SET role = 'ROLE_ADMIN' WHERE id = ?", actor.id())).isOne();
            }
            Account current = i == 0 ? actor : new Account(actor.id(), actor.email(), loginJwt(actor.email()));
            Holder roleChange = hold("SELECT pg_advisory_xact_lock(?) IS NULL", AdvisoryLockKeys.ROLE_CHANGE, REVOKE, actor.id());
            try {
                CompletableFuture<Res> request = CompletableFuture.supplyAsync(() -> switch (kind) {
                    case "create" -> create(current, body("새 공지", "본문", false, null, null));
                    case "put" -> put(current, draft, "\"0\"", body("바꿈", "본문", false, null, null));
                    case "publish" -> publish(current, draft, "\"0\"");
                    case "unpublish" -> unpublish(current, published, etagOf(published));
                    default -> remove(current, published, etagOf(published));
                });
                awaitWaiters(AdvisoryLockKeys.ROLE_CHANGE, "ShareLock", 1);
                roleChange.release();   // 회수(역할 ROLE_USER + token_version + 1) 커밋
                Res r = request.get(30, TimeUnit.SECONDS);
                assertThat(r.status()).as(kind + " " + r.body()).isEqualTo(403);
                assertThat(r.json().get("code").asString()).isEqualTo("FORBIDDEN");
                assertThat(r.json().get("message").asString()).isEqualTo("관리자 권한이 필요한 기능입니다.");   // X13 오류 문구 1-3: 잠금 뒤 서비스 재확인
            } finally {
                roleChange.abandon();
            }
            assertThat(role(actor.id())).isEqualTo("ROLE_USER");
            assertThat(row(draft)).as(kind).isEqualTo(draftBefore);
            assertThat(row(published)).as(kind).isEqualTo(publishedBefore);
            assertThat(noticeCount()).as(kind).isEqualTo(notices);
            assertThat(auditCount()).as(kind).isEqualTo(audits);
        }
    }

    @Test
    void sharedHoldersDoNotBlockEachOther() {
        Account admin = admin("x8-admin@example.com");
        Holder shared = hold("SELECT pg_advisory_xact_lock_shared(?) IS NULL", AdvisoryLockKeys.ROLE_CHANGE);
        try {
            Res r = create(admin, body("공유 잠금 중 생성", "본문", false, null, null));   // 기다리지 않고 바로 진행
            assertThat(r.status()).isEqualTo(201);
            long id = r.json().get("id").asLong();
            assertThat(publish(admin, id, "\"0\"").status()).isEqualTo(200);
        } finally {
            shared.release();
        }
        assertThat(auditCount()).isEqualTo(2);
    }

    private String loginJwt(String email) {
        com.soloproject.backend.global.ratelimit.RateLimiterTestAccess.reset(rateLimiter);
        Res r = postJson("/api/v1/auth/login", signupJson(email, PASSWORD));
        assertThat(r.status()).isEqualTo(200);
        return r.json().get("accessToken").asString();
    }
}

package com.soloproject.backend.notice;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.db.AdvisoryLockKeys;

/**
 * 통합 테스트 (PX X8, SPEC §10.6 Q5, AGENTS §9.5 "공지 (X8)" 고정 상한): 셈 대상은 삭제되지 않은 PUBLISHED 고정 공지(기간 무관, DRAFT·삭제 제외).
 * 셈 대상을 늘리는 요청(게시 중 공지를 고정으로 PUT, 고정 공지 publish)만 검사하고, 6번째는 409 NOTICE_PIN_LIMIT_EXCEEDED이며 아무것도 바뀌지 않는다.
 * 기존 고정은 자동 해제하지 않는다. 동시성은 실제 별도 연결이 NOTICE_PIN을 쥔 동안 두 관리자의 요청이 모두 그 잠금을 기다리는 것을 pg_locks로
 * 확인한 뒤 놓아(결정적 경쟁) 5라운드 반복한다.
 */
class NoticePinLimitIntegrationTest extends NoticeApiTestSupport {

    private void assertPinLimit(Res r) {
        assertThat(r.status()).as(r.body()).isEqualTo(409);
        assertThat(r.json().get("code").asString()).isEqualTo("NOTICE_PIN_LIMIT_EXCEEDED");
        assertThat(r.json().has("errors")).isFalse();
    }

    private long publishedPinned(Account admin, String title, Instant starts, Instant ends) {
        long id = createId(admin, title, true, starts, ends);
        publishNow(admin, id);
        return id;
    }

    @Test
    void countIncludesOutOfPeriodPublishedButNotDraftsOrDeleted() {
        Account admin = admin("x8-admin@example.com");
        Instant now = clock.instant();
        publishedPinned(admin, "기간 끝난 고정", now.minus(Duration.ofDays(3)), now.minus(Duration.ofDays(1)));
        publishedPinned(admin, "시작 전 고정", now.plus(Duration.ofDays(1)), null);
        publishedPinned(admin, "고정 1", null, null);
        publishedPinned(admin, "고정 2", null, null);
        long deleted = publishedPinned(admin, "삭제될 고정", null, null);
        assertThat(remove(admin, deleted, etagOf(deleted)).status()).isEqualTo(204);
        long unpublished = publishedPinned(admin, "게시 취소될 고정", null, null);
        assertThat(unpublish(admin, unpublished, etagOf(unpublished)).status()).isEqualTo(200);
        createId(admin, "고정 초안", true, null, null);
        assertThat(publishedPinnedCount()).isEqualTo(4);   // 기간 밖 2 + 노출 2, 삭제·초안·게시 취소 제외

        publishedPinned(admin, "다섯 번째", null, null);
        assertThat(publishedPinnedCount()).isEqualTo(5);
        // 공개 고정 배열은 노출 중인 3개뿐이어도 상한은 5개로 찬다
        assertThat(get("/api/v1/notices").json().get("pinned")).hasSize(3);

        long sixth = createId(admin, "여섯 번째", true, null, null);   // 초안 작성은 고정이어도 허용
        Map<String, Object> before = row(sixth);
        long audits = auditCount();
        assertPinLimit(publish(admin, sixth, etagOf(sixth)));
        assertThat(row(sixth)).isEqualTo(before);
        assertThat(auditCount()).isEqualTo(audits);
        assertThat(publishedPinnedCount()).isEqualTo(5);
        // 게시 취소된 고정 공지를 다시 게시하는 것도 셈을 늘리므로 409
        assertPinLimit(publish(admin, unpublished, etagOf(unpublished)));
    }

    @Test
    void sixthPinViaPutIsRejectedAndNothingIsAutoUnpinned() {
        Account admin = admin("x8-admin@example.com");
        List<Long> pinned = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            pinned.add(publishedPinned(admin, "고정" + i, null, null));
        }
        long normal = createId(admin, "일반", false, null, null);
        String etag = publishNow(admin, normal);
        Map<String, Object> before = row(normal);
        long audits = auditCount();

        Res r = put(admin, normal, etag, body("일반", "본문 일반", true, null, null));
        assertPinLimit(r);
        assertThat(row(normal)).isEqualTo(before);
        assertThat(auditCount()).isEqualTo(audits);
        for (long id : pinned) {
            assertThat(row(id).get("pinned")).as("자동 해제 없음 " + id).isEqualTo(true);
        }
        // 셈을 늘리지 않는 변경은 허용: 고정 공지 내용 수정, 초안을 고정으로 수정, 고정 해제
        assertThat(put(admin, pinned.get(0), etagOf(pinned.get(0)), body("고정0 수정", "본문", true, null, null)).status()).isEqualTo(200);
        long draft = createId(admin, "초안", false, null, null);
        assertThat(put(admin, draft, "\"0\"", body("초안", "본문", true, null, null)).status()).isEqualTo(200);
        assertThat(create(admin, body("고정 초안", "본문", true, null, null)).status()).isEqualTo(201);
        assertThat(put(admin, pinned.get(1), etagOf(pinned.get(1)), body("고정1", "본문", false, null, null)).status()).isEqualTo(200);
        assertThat(publishedPinnedCount()).isEqualTo(4);
        // 자리가 나면 같은 요청이 성공
        assertThat(put(admin, normal, etag, body("일반", "본문 일반", true, null, null)).status()).isEqualTo(200);
        assertThat(publishedPinnedCount()).isEqualTo(5);
        assertPinLimit(publish(admin, draft, etagOf(draft)));
    }

    /**
     * 관리자 두 명이 서로 다른 공지로 동시에 6번째 고정을 만들려 한다(라운드 0~2: 게시 중 공지 고정 PUT, 3~4: 고정 초안 publish).
     * 실제 별도 연결이 NOTICE_PIN을 쥔 동안 두 요청이 모두 그 잠금을 기다리는 것을 확인하고 놓는다. 정확히 하나만 성공하고 고정은 5개다.
     */
    @Test
    void twoAdminsRacingForTheSixthPinNeverExceedFiveOverFiveRounds() throws Exception {
        Account a1 = admin("x8-admin1@example.com");
        Account a2 = admin("x8-admin2@example.com");
        for (int i = 0; i < 4; i++) {
            publishedPinned(a1, "고정" + i, null, null);
        }
        for (int round = 0; round < 5; round++) {
            boolean viaPublish = round >= 3;
            long n1;
            long n2;
            if (viaPublish) {
                n1 = createId(a1, "후보A" + round, true, null, null);
                n2 = createId(a2, "후보B" + round, true, null, null);
            } else {
                n1 = createId(a1, "후보A" + round, false, null, null);
                publishNow(a1, n1);
                n2 = createId(a2, "후보B" + round, false, null, null);
                publishNow(a2, n2);
            }
            assertThat(publishedPinnedCount()).isEqualTo(4);
            long audits = auditCount();
            String e1 = etagOf(n1);
            String e2 = etagOf(n2);
            Holder holder = hold("SELECT pg_advisory_xact_lock(?) IS NULL", AdvisoryLockKeys.NOTICE_PIN);
            try {
                CompletableFuture<Res> r1 = CompletableFuture.supplyAsync(() -> viaPublish ? publish(a1, n1, e1)
                        : put(a1, n1, e1, body("후보A", "본문", true, null, null)));
                CompletableFuture<Res> r2 = CompletableFuture.supplyAsync(() -> viaPublish ? publish(a2, n2, e2)
                        : put(a2, n2, e2, body("후보B", "본문", true, null, null)));
                awaitWaiters(AdvisoryLockKeys.NOTICE_PIN, "ExclusiveLock", 2);
                assertThat(advisoryHolders(AdvisoryLockKeys.ROLE_CHANGE, "ShareLock")).isEqualTo(2);   // 두 요청 모두 공유 잠금을 먼저 얻음
                holder.release();
                List<Integer> statuses = List.of(r1.get(30, TimeUnit.SECONDS).status(), r2.get(30, TimeUnit.SECONDS).status());
                assertThat(statuses).as("round " + round).containsExactlyInAnyOrder(200, 409);
                Res loser = r1.get().status() == 409 ? r1.get() : r2.get();
                assertThat(loser.json().get("code").asString()).isEqualTo("NOTICE_PIN_LIMIT_EXCEEDED");
            } finally {
                holder.abandon();
            }
            assertThat(publishedPinnedCount()).as("round " + round).isEqualTo(5);
            assertThat(auditCount()).isEqualTo(audits + 1);   // 성공 1건만 감사
            long winner = row(n1).get("pinned").equals(true) && "PUBLISHED".equals(row(n1).get("status")) ? n1 : n2;
            long loserId = winner == n1 ? n2 : n1;
            assertThat(version(loserId)).isEqualTo(viaPublish ? 0 : 1);   // 진 쪽은 그대로
            // 다음 라운드 준비: 이긴 공지의 고정을 해제해 4개로
            assertThat(put(a1, winner, etagOf(winner), body("정리", "본문", false, null, null)).status()).isEqualTo(200);
        }
    }
}

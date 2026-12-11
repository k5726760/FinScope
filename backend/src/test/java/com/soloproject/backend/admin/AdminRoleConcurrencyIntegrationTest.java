package com.soloproject.backend.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * 통합 테스트 (PX X7, SPEC §10.5, AGENTS §9.5): 역할 변경의 동시 실행. 실제 HTTP 요청을 동시에 보내 각자 독립된 트랜잭션·연결로 실행한다
 * (sleep에 기대지 않고 시작 시점을 래치로 맞춘다). advisory {@code ROLE_CHANGE} 잠금으로 직렬화되어 관리자가 0명이 되지 않고, 같은 변경은 한 번만 반영된다.
 */
class AdminRoleConcurrencyIntegrationTest extends AdminApiTestSupport {

    private static final int ROUNDS = 5;

    /** 관리자 둘이 서로를 동시에 회수: 정확히 하나만 성공하고 관리자 1명이 남는다 (동시 회수 2건 중 1건) */
    @Test
    void mutualRevokeKeepsAtLeastOneAdmin() {
        for (int round = 0; round < ROUNDS; round++) {
            Account a = admin("x7-mutual-a" + round + "@example.com");
            Account b = admin("x7-mutual-b" + round + "@example.com");
            long auditsBefore = auditCount();
            List<Integer> statuses = concurrently(2, i -> i == 0
                    ? changeRole(a, b.id(), "ROLE_USER").status()
                    : changeRole(b, a.id(), "ROLE_USER").status());
            assertThat(statuses).as("round %d %s", round, statuses).containsOnlyOnce(200);
            int other = statuses.get(0) == 200 ? statuses.get(1) : statuses.get(0);
            // 먼저 끝난 회수가 상대 행위자를 일반 사용자로 만들고 token_version을 올린다: 늦은 요청은 인증(401) 또는 잠금 뒤 재확인(403)에서 거부
            assertThat(other).as("round %d", round).isIn(401, 403, 409);
            assertThat(adminCount()).as("round %d", round).isOne();
            assertThat(auditCount() - auditsBefore).isOne();
            // 다음 라운드 준비: 남은 관리자를 일반 사용자로(테스트 준비 UPDATE)
            jdbcTemplate.update("UPDATE users SET role = 'ROLE_USER' WHERE id IN (?, ?)", a.id(), b.id());
        }
    }

    /** 한 관리자가 자기 자신과 다른 관리자를 동시에 회수: 관리자 2명 중 1명만 회수되고 마지막 관리자는 남는다 */
    @Test
    void concurrentRevokesByOneActorNeverRemoveTheLastAdmin() {
        for (int round = 0; round < ROUNDS; round++) {
            Account a = admin("x7-self-a" + round + "@example.com");
            Account b = admin("x7-self-b" + round + "@example.com");
            List<Integer> statuses = concurrently(2, i -> changeRole(a, i == 0 ? a.id() : b.id(), "ROLE_USER").status());
            assertThat(statuses).as("round %d %s", round, statuses).containsOnlyOnce(200);
            assertThat(Set.of(401, 403, 409)).contains(statuses.get(0) == 200 ? statuses.get(1) : statuses.get(0));
            assertThat(adminCount()).as("round %d", round).isOne();
            jdbcTemplate.update("UPDATE users SET role = 'ROLE_USER' WHERE id IN (?, ?)", a.id(), b.id());
        }
    }

    /** 두 관리자가 같은 대상을 동시에 승격: 한 번만 바뀌고(token_version +1, 감사 1건) 다른 하나는 changed=false */
    @Test
    void concurrentGrantsOfTheSameTargetApplyOnce() {
        Account a = admin("x7-grant-a@example.com");
        Account b = admin("x7-grant-b@example.com");
        for (int round = 0; round < ROUNDS; round++) {
            Account target = user("x7-grant-t" + round + "@example.com");
            long auditsBefore = auditCount();
            List<String> results = concurrently(2, i -> {
                Res r = changeRole(i == 0 ? a : b, target.id(), "ROLE_ADMIN");
                return r.status() + ":" + r.json().get("changed").asBoolean();
            });
            assertThat(results).as("round %d", round).containsExactlyInAnyOrder("200:true", "200:false");
            assertThat(role(target.id())).isEqualTo("ROLE_ADMIN");
            assertThat(tokenVersion(target.id())).isOne();
            assertThat(auditCount() - auditsBefore).isOne();
        }
    }

    /** 다른 관리자 셋 중 둘을 동시에 회수: 둘 다 성공해도 관리자 1명이 남는다(남는 수를 잠금 뒤에 센다) */
    @Test
    void concurrentRevokesOfTwoOthersSucceedWhileOneAdminRemains() {
        Account c = admin("x7-three-c@example.com");
        Account a = admin("x7-three-a@example.com");
        Account b = admin("x7-three-b@example.com");
        List<Integer> statuses = concurrently(2, i -> changeRole(c, i == 0 ? a.id() : b.id(), "ROLE_USER").status());
        assertThat(statuses).containsExactly(200, 200);
        assertThat(adminCount()).isOne();
        assertThat(role(c.id())).isEqualTo("ROLE_ADMIN");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM admin_audit_logs WHERE action = 'ROLE_REVOKE'", Long.class))
                .isEqualTo(2);
        // 마지막 관리자 c의 자기 회수는 거부
        assertThat(changeRole(c, c.id(), "ROLE_USER").status()).isEqualTo(409);
    }
}

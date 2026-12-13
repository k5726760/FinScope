package com.soloproject.backend.notice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.soloproject.backend.admin.AdminAuditAction;
import com.soloproject.backend.admin.AdminAuditLogRepository;

/**
 * 통합 테스트 (PX X8 D3, SPEC §10.6 "공지 변경과 감사 기록은 같은 트랜잭션"): 공지 변경 뒤의 감사 INSERT가 실패하면 공지 변경도 롤백된다
 * (생성 행 없음, 내용·상태·고정·version·deleted_at 그대로). 응답은 500이고 내부 정보가 없다. 감사 저장소만 테스트용 spy로 바꾼다(운영 코드 불변).
 */
class NoticeAtomicityIntegrationTest extends NoticeApiTestSupport {

    @MockitoSpyBean
    private AdminAuditLogRepository audit;

    @Test
    void auditFailureRollsBackEveryNoticeChange() {
        Account admin = admin("x8-admin@example.com");
        long draft = createId(admin, "초안", true, null, null);
        long published = createId(admin, "게시", false, null, null);
        publishNow(admin, published);
        Map<String, Object> draftBefore = row(draft);
        Map<String, Object> publishedBefore = row(published);
        long notices = noticeCount();
        long audits = auditCount();
        doThrow(new IllegalStateException("simulated audit failure")).when(audit)
                .insert(any(), any(AdminAuditAction.class), anyString(), anyLong(), anyMap(), any());

        List<Res> responses = List.of(create(admin, body("새 공지", "본문", false, null, null)),
                put(admin, draft, "\"0\"", body("바꿈", "본문", false, null, null)), publish(admin, draft, "\"0\""),
                unpublish(admin, published, etagOf(published)), remove(admin, published, etagOf(published)),
                put(admin, published, etagOf(published), body("게시", "본문 게시", true, null, null)));
        for (Res r : responses) {
            assertThat(r.status()).isEqualTo(500);
            assertThat(r.json().get("code").asString()).isEqualTo("INTERNAL_ERROR");
            assertThat(r.body()).doesNotContain("simulated", "IllegalState", "admin_audit_logs", "notices");
        }
        assertThat(row(draft)).isEqualTo(draftBefore);
        assertThat(row(published)).isEqualTo(publishedBefore);
        assertThat(noticeCount()).isEqualTo(notices);
        assertThat(auditCount()).isEqualTo(audits);
        assertThat(publishedPinnedCount()).isZero();
    }
}

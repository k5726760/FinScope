package com.soloproject.backend.notice;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.admin.AdminAuditAction;
import com.soloproject.backend.admin.AdminAuditLogRepository;
import com.soloproject.backend.admin.RoleChangeProcedure;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

/**
 * 공지 변경의 짧은 쓰기 트랜잭션 (SPEC §10.6, PX X8 D2·D3·D4·D5). {@link AdminNoticeService}와 다른 빈으로 두어 트랜잭션 프록시를 거친다.
 * <p>
 * <b>잠금 순서 (D2, 2026-12-11 사용자 승인으로 SPEC §10.6 보완):</b>
 * <ol>
 *   <li>{@code ROLE_CHANGE} advisory <b>공유</b> 잠금 — 역할 변경·최초 지정(배타)과 줄을 선다. 공유끼리는 막지 않는다.</li>
 *   <li>{@code NOTICE_PIN} advisory 배타 잠금 — PUT·publish·unpublish·DELETE만(생성은 고정 개수를 늘리지 않으므로 잡지 않는다).</li>
 *   <li>행위자 역할 재확인 — 일반 SELECT. 격리 수준을 READ COMMITTED로 고정하므로 잠금을 얻은 뒤 시작한 문장은 그 전에 커밋된 회수를 본다.
 *       관리자가 아니면 403(전체 롤백).</li>
 *   <li>대상 {@code notices} 행 {@code FOR NO KEY UPDATE} → 버전 확인 → 필요한 경우 고정 개수 → 갱신 → 감사 INSERT(같은 트랜잭션).</li>
 * </ol>
 * users 행은 잠그지 않는다(감사·작성자 FK의 {@code FOR KEY SHARE}만). 공유 → 배타 승격은 없다. lock_timeout·503·자동 재시도는 두지 않는다
 * (교착만 기존 DeadlockRetry 규칙).
 * <p>
 * 감사 detail(D3): source, requestId(서버 생성일 때만), 상태·고정 전후, 새 version, 바뀐 필드 이름. 제목·본문·기간 원문은 넣지 않는다.
 */
@Service
public class NoticeWriter {

    static final String SOURCE_API = "API";
    static final String TARGET_NOTICE = "NOTICE";

    private final NoticeRepository notices;
    private final AdminAuditLogRepository audit;
    private final Clock clock;

    NoticeWriter(NoticeRepository notices, AdminAuditLogRepository audit, Clock clock) {
        this.notices = notices;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public NoticeRow create(long actorUserId, NoticeInput in, String requestId) {
        notices.lockRoleChangeShared();
        requireAdmin(actorUserId);
        Instant now = now();
        NoticeRow created = notices.insert(in, actorUserId, now);
        Map<String, Object> detail = detail(requestId);
        detail.put("toStatus", created.status());
        detail.put("toPinned", created.pinned());
        detail.put("version", created.version());
        audit.insert(actorUserId, AdminAuditAction.NOTICE_CREATE, TARGET_NOTICE, created.id(), detail, now);
        return created;
    }

    /** PUT: 모든 필드 교체. 값이 모두 같으면 no-op(200, 버전·시각·감사 변화 없음) */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public NoticeRow update(long actorUserId, long id, long ifMatch, NoticeInput in, String requestId) {
        NoticeRow row = begin(actorUserId, id);
        requireLive(row);
        requireVersion(row, ifMatch);
        List<String> changed = changedFields(row, in);
        if (changed.isEmpty()) {
            return row;
        }
        if (row.published() && !row.pinned() && in.pinned()) {
            requirePinCapacity();
        }
        Instant now = now();
        NoticeRow saved = notices.update(row.withContent(in, NoticeRow.sortAt(row.publishedAt(), in.publishStartsAt())), row.version(),
                actorUserId, now);
        Map<String, Object> detail = detail(requestId);
        detail.put("changedFields", changed);
        if (row.pinned() != saved.pinned()) {
            detail.put("fromPinned", row.pinned());
            detail.put("toPinned", saved.pinned());
        }
        detail.put("version", saved.version());
        audit.insert(actorUserId, AdminAuditAction.NOTICE_UPDATE, TARGET_NOTICE, id, detail, now);
        return saved;
    }

    /** 게시. 이미 게시 중이면 no-op. 게시할 때마다 published_at·sort_at을 지금으로 갱신한다(게시 취소 후 재게시 포함) */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public NoticeRow publish(long actorUserId, long id, long ifMatch, String requestId) {
        NoticeRow row = begin(actorUserId, id);
        requireLive(row);
        requireVersion(row, ifMatch);
        if (row.published()) {
            return row;
        }
        if (row.pinned()) {
            requirePinCapacity();
        }
        Instant now = now();
        NoticeRow saved = notices.update(row.withStatus(NoticeRepository.PUBLISHED, now, NoticeRow.sortAt(now, row.publishStartsAt())),
                row.version(), actorUserId, now);
        auditStatus(actorUserId, AdminAuditAction.NOTICE_PUBLISH, row, saved, requestId, now);
        return saved;
    }

    /** 게시 취소. 이미 초안이면 no-op. published_at·sort_at은 그대로 둔다(가장 최근 게시 시각) */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public NoticeRow unpublish(long actorUserId, long id, long ifMatch, String requestId) {
        NoticeRow row = begin(actorUserId, id);
        requireLive(row);
        requireVersion(row, ifMatch);
        if (!row.published()) {
            return row;
        }
        Instant now = now();
        NoticeRow saved = notices.update(row.withStatus(NoticeRepository.DRAFT, row.publishedAt(), row.sortAt()), row.version(),
                actorUserId, now);
        auditStatus(actorUserId, AdminAuditAction.NOTICE_UNPUBLISH, row, saved, requestId, now);
        return saved;
    }

    /**
     * 소프트 삭제 (D5). 이미 삭제된 공지는 버전과 관계없이 204 멱등이다: 삭제가 version을 올리므로, 성공한 삭제를 같은 If-Match로 재전송하면
     * 항상 버전이 다르다. 거래 삭제(TransactionService#delete)와 같은 순서(삭제 여부 → 버전)다. If-Match 누락은 컨트롤러에서 먼저 400.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(long actorUserId, long id, long ifMatch, String requestId) {
        NoticeRow row = begin(actorUserId, id);
        if (row == null) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        if (row.deleted()) {
            return;
        }
        requireVersion(row, ifMatch);
        Instant now = now();
        NoticeRow saved = notices.update(row.withDeletedAt(now), row.version(), actorUserId, now);
        Map<String, Object> detail = detail(requestId);
        detail.put("fromStatus", row.status());
        detail.put("version", saved.version());
        audit.insert(actorUserId, AdminAuditAction.NOTICE_DELETE, TARGET_NOTICE, id, detail, now);
    }

    // ================================================================== 공통 단계

    /** D2 순서: ROLE_CHANGE 공유 → NOTICE_PIN 배타 → 행위자 재확인 → 대상 행 잠금. 행이 없으면 null */
    private NoticeRow begin(long actorUserId, long id) {
        notices.lockRoleChangeShared();
        notices.lockNoticePin();
        requireAdmin(actorUserId);
        return notices.lock(id).orElse(null);
    }

    private void requireAdmin(long actorUserId) {
        // 인증 필터가 요청 시작 때 읽은 역할은 잠금 대기 중 회수됐을 수 있다: 잠금 뒤 다시 읽는다
        if (!RoleChangeProcedure.ROLE_ADMIN.equals(notices.actorRole(actorUserId).orElse(null))) {
            throw new ApiException(ErrorCode.FORBIDDEN, ErrorCode.ADMIN_REQUIRED_MESSAGE);
        }
    }

    private static void requireLive(NoticeRow row) {
        if (row == null || row.deleted()) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
    }

    private static void requireVersion(NoticeRow row, long ifMatch) {
        if (row.version() != ifMatch) {
            throw new ApiException(ErrorCode.CONCURRENT_MODIFICATION);
        }
    }

    /** 셈 대상이 하나 늘어나는 요청만 부른다. 이미 5개면 409, 아무것도 바꾸지 않는다(기존 고정 자동 해제 없음) */
    private void requirePinCapacity() {
        if (notices.countPublishedPinned() >= NoticeQueryService.PINNED_MAX) {
            throw new ApiException(ErrorCode.NOTICE_PIN_LIMIT_EXCEEDED);
        }
    }

    private static List<String> changedFields(NoticeRow row, NoticeInput in) {
        List<String> changed = new ArrayList<>();
        if (!row.title().equals(in.title())) {
            changed.add("title");
        }
        if (!row.body().equals(in.body())) {
            changed.add("body");
        }
        if (row.pinned() != in.pinned()) {
            changed.add("pinned");
        }
        if (!Objects.equals(row.publishStartsAt(), in.publishStartsAt())) {
            changed.add("publishStartsAt");
        }
        if (!Objects.equals(row.publishEndsAt(), in.publishEndsAt())) {
            changed.add("publishEndsAt");
        }
        return changed;
    }

    private void auditStatus(long actorUserId, AdminAuditAction action, NoticeRow before, NoticeRow after, String requestId,
                             Instant now) {
        Map<String, Object> detail = detail(requestId);
        detail.put("fromStatus", before.status());
        detail.put("toStatus", after.status());
        detail.put("version", after.version());
        audit.insert(actorUserId, action, TARGET_NOTICE, after.id(), detail, now);
    }

    private static Map<String, Object> detail(String requestId) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("source", SOURCE_API);
        if (requestId != null) {   // 서버가 직접 만든 요청 ID만 온다(RequestIdFilter.serverGeneratedRequestId)
            detail.put("requestId", requestId);
        }
        return detail;
    }

    /** DB(timestamptz) 정밀도인 마이크로초로 맞춘다: 커서·비교 값이 저장 값과 같다 */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

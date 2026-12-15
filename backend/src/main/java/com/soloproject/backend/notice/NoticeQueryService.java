package com.soloproject.backend.notice;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.notice.dto.AdminNoticePage;
import com.soloproject.backend.notice.dto.AdminNoticeView;
import com.soloproject.backend.notice.dto.NoticePage;
import com.soloproject.backend.notice.dto.NoticeView;

import tools.jackson.databind.json.JsonMapper;

/**
 * 공지 조회 (API §9.4, SPEC §10.6, PX X8). 공개 조회는 노출 조건(게시·삭제 아님·시작 포함·종료 제외)을 Clock의 현재 시각으로 판정한다.
 * 응답 시각은 KST 초 단위다.
 */
@Service
public class NoticeQueryService {

    /** 고정 공지 최대 수 (SPEC §10.6 Q5). 첫 페이지 고정 배열의 최대 길이이기도 하다 */
    static final int PINNED_MAX = 5;

    /**
     * 공개·관리자 공지 상세 조회에서 대상이 없을 때의 문구 (2026-12-15 X13 오류 문구 개선 1-2). 없음·삭제·미게시·게시 해제·공개 기간 밖을
     * 구분하지 않는다. 코드는 RESOURCE_NOT_FOUND 그대로이고, 공지 변경 경로(NoticeWriter)와 공통 문구는 바꾸지 않는다.
     */
    public static final String NOTICE_NOT_FOUND_MESSAGE = "공지사항을 찾을 수 없습니다.";

    private final NoticeRepository notices;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    NoticeQueryService(NoticeRepository notices, JsonMapper jsonMapper, Clock clock) {
        this.notices = notices;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public NoticePage publicPage(int limit, String cursor) {
        NoticeCursor.PublicKey key = NoticeCursor.decodePublic(jsonMapper, cursor);
        Instant now = clock.instant();
        List<NoticeView> pinned = key == null
                ? notices.visiblePinned(now, PINNED_MAX).stream().map(NoticeQueryService::publicView).toList()
                : List.of();
        List<NoticeRow> rows = notices.visibleItems(now, key == null ? null : key.sortAt(), key == null ? null : key.id(), limit + 1);
        boolean hasNext = rows.size() > limit;
        List<NoticeRow> page = hasNext ? rows.subList(0, limit) : rows;
        String next = null;
        if (hasNext) {
            NoticeRow last = page.getLast();
            next = NoticeCursor.encodePublic(jsonMapper, last.sortAt(), last.id());
        }
        return new NoticePage(pinned, page.stream().map(NoticeQueryService::publicView).toList(), next, hasNext);
    }

    @Transactional(readOnly = true)
    public NoticeView publicDetail(long id) {
        return notices.findVisible(id, clock.instant()).map(NoticeQueryService::publicView)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, NOTICE_NOT_FOUND_MESSAGE));
    }

    @Transactional(readOnly = true)
    public AdminNoticePage adminPage(int limit, String cursor) {
        Long afterId = NoticeCursor.decodeAdmin(jsonMapper, cursor);
        List<NoticeRow> rows = notices.adminPage(afterId, limit + 1);
        boolean hasNext = rows.size() > limit;
        List<NoticeRow> page = hasNext ? rows.subList(0, limit) : rows;
        String next = hasNext ? NoticeCursor.encodeAdmin(jsonMapper, page.getLast().id()) : null;
        return new AdminNoticePage(page.stream().map(NoticeQueryService::adminView).toList(), next, hasNext);
    }

    @Transactional(readOnly = true)
    public AdminNoticeView adminDetail(long id) {
        return notices.findActive(id).map(NoticeQueryService::adminView)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, NOTICE_NOT_FOUND_MESSAGE));
    }

    static NoticeView publicView(NoticeRow r) {
        return new NoticeView(r.id(), r.title(), r.body(), r.pinned(), display(r.publishedAt()), display(r.publishStartsAt()),
                display(r.publishEndsAt()), display(r.updatedAt()));
    }

    static AdminNoticeView adminView(NoticeRow r) {
        return new AdminNoticeView(r.id(), r.title(), r.body(), r.status(), r.pinned(), display(r.publishedAt()),
                display(r.publishStartsAt()), display(r.publishEndsAt()), r.createdBy(), r.updatedBy(), display(r.createdAt()),
                display(r.updatedAt()), r.version());
    }

    private static OffsetDateTime display(Instant i) {
        return i == null ? null : i.truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime();
    }
}

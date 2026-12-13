package com.soloproject.backend.notice;

import org.springframework.stereotype.Service;

import com.soloproject.backend.global.db.DeadlockRetry;
import com.soloproject.backend.notice.dto.AdminNoticeView;
import com.soloproject.backend.notice.dto.NoticeRequest;

/**
 * 관리자 공지 변경 조율 (SPEC §10.6, PX X8). 입력 검증은 트랜잭션 전에 하고, 쓰기 트랜잭션은 트랜잭션 밖에서 {@link DeadlockRetry}로 감싼다
 * (교착 40P01만 새 트랜잭션으로 1회 재시도, AGENTS §2). 공지 트랜잭션에는 lock_timeout을 두지 않는다(SPEC §10.6).
 */
@Service
public class AdminNoticeService {

    private final NoticeWriter writer;
    private final DeadlockRetry deadlockRetry;

    AdminNoticeService(NoticeWriter writer, DeadlockRetry deadlockRetry) {
        this.writer = writer;
        this.deadlockRetry = deadlockRetry;
    }

    public AdminNoticeView create(long actorUserId, NoticeRequest request, String requestId) {
        NoticeInput in = NoticeInput.from(request);
        return NoticeQueryService.adminView(deadlockRetry.run("notice-create", () -> writer.create(actorUserId, in, requestId)));
    }

    public AdminNoticeView update(long actorUserId, long id, long ifMatch, NoticeRequest request, String requestId) {
        NoticeInput in = NoticeInput.from(request);
        return NoticeQueryService.adminView(
                deadlockRetry.run("notice-update", () -> writer.update(actorUserId, id, ifMatch, in, requestId)));
    }

    public AdminNoticeView publish(long actorUserId, long id, long ifMatch, String requestId) {
        return NoticeQueryService.adminView(deadlockRetry.run("notice-publish", () -> writer.publish(actorUserId, id, ifMatch, requestId)));
    }

    public AdminNoticeView unpublish(long actorUserId, long id, long ifMatch, String requestId) {
        return NoticeQueryService.adminView(
                deadlockRetry.run("notice-unpublish", () -> writer.unpublish(actorUserId, id, ifMatch, requestId)));
    }

    public void delete(long actorUserId, long id, long ifMatch, String requestId) {
        deadlockRetry.runVoid("notice-delete", () -> writer.delete(actorUserId, id, ifMatch, requestId));
    }
}

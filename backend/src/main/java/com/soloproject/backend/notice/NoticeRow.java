package com.soloproject.backend.notice;

import java.time.Instant;

/** notices 한 행 (SCHEMA §12.4). 시각은 DB 정밀도(마이크로초) 그대로 */
record NoticeRow(long id, String title, String body, String status, boolean pinned, Instant publishStartsAt, Instant publishEndsAt,
                 Instant publishedAt, Instant sortAt, Long createdBy, Long updatedBy, Instant createdAt, Instant updatedAt,
                 Instant deletedAt, long version) {

    boolean published() {
        return NoticeRepository.PUBLISHED.equals(status);
    }

    boolean deleted() {
        return deletedAt != null;
    }

    NoticeRow withContent(NoticeInput in, Instant sortAt) {
        return new NoticeRow(id, in.title(), in.body(), status, in.pinned(), in.publishStartsAt(), in.publishEndsAt(), publishedAt,
                sortAt, createdBy, updatedBy, createdAt, updatedAt, deletedAt, version);
    }

    NoticeRow withStatus(String newStatus, Instant newPublishedAt, Instant newSortAt) {
        return new NoticeRow(id, title, body, newStatus, pinned, publishStartsAt, publishEndsAt, newPublishedAt, newSortAt, createdBy,
                updatedBy, createdAt, updatedAt, deletedAt, version);
    }

    NoticeRow withDeletedAt(Instant at) {
        return new NoticeRow(id, title, body, status, pinned, publishStartsAt, publishEndsAt, publishedAt, sortAt, createdBy, updatedBy,
                createdAt, updatedAt, at, version);
    }

    /** sort_at = GREATEST(published_at, COALESCE(publish_starts_at, published_at)) (SPEC §10.6). 게시한 적이 없으면 null */
    static Instant sortAt(Instant publishedAt, Instant publishStartsAt) {
        if (publishedAt == null) {
            return null;
        }
        return publishStartsAt != null && publishStartsAt.isAfter(publishedAt) ? publishStartsAt : publishedAt;
    }
}

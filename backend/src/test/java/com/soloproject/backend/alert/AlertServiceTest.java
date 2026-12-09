package com.soloproject.backend.alert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.alert.dto.AlertPage;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;

import tools.jackson.databind.json.JsonMapper;

/** P6-5 서비스: limit + 1 조회·다음 커서·저장 데이터 오류 500·읽음 404 (Mockito 리포지토리, Spring·DB 없음) */
class AlertServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T = Instant.parse("2026-11-24T06:31:05.123456Z");

    private final AlertRepository repo = mock(AlertRepository.class);
    private final AlertService service = new AlertService(repo, new AlertViewMapper(JSON), JSON);

    private static AlertRepository.AlertRow budget(long id, Instant createdAt) {
        return new AlertRepository.AlertRow(id, "DAILY_BUDGET_EXCEEDED", LocalDate.parse("2019-09-30"), "m", null,
                "{\"spent\":2,\"budget\":1,\"over\":1}", false, createdAt, false, false, false);
    }

    private static List<AlertRepository.AlertRow> rows(int n) {
        List<AlertRepository.AlertRow> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            list.add(budget(100 - i, T.minusNanos(1_000L * i)));
        }
        return list;
    }

    @Test
    void readsLimitPlusOneAndBuildsTheCursorFromTheLastReturnedItem() {
        when(repo.listOwned(7, false, null, null, 3)).thenReturn(rows(3));
        AlertPage page = service.list(7, false, 2, null);
        assertThat(page.items()).extracting(v -> v.id()).containsExactly(100L, 99L);
        assertThat(page.hasNext()).isTrue();
        assertThat(AlertCursor.decode(JSON, page.nextCursor()))
                .isEqualTo(new AlertCursor.Key(T.minusNanos(1_000), 99));   // 추가로 읽은 98번이 아님
    }

    @Test
    void lastPageAndEmptyPageHaveNoCursor() {
        when(repo.listOwned(7, true, null, null, 3)).thenReturn(rows(2));
        AlertPage last = service.list(7, true, 2, "");
        assertThat(last.items()).hasSize(2);
        assertThat(last.hasNext()).isFalse();
        assertThat(last.nextCursor()).isNull();

        when(repo.listOwned(7, false, null, null, 51)).thenReturn(List.of());
        AlertPage empty = service.list(7, false, 50, null);
        assertThat(empty.items()).isEmpty();
        assertThat(empty.hasNext()).isFalse();
        assertThat(empty.nextCursor()).isNull();
    }

    @Test
    void cursorKeyAndFilterArePassedWithTheAuthenticatedUser() {
        String cursor = AlertCursor.encode(JSON, T, 55);
        when(repo.listOwned(9, true, T, 55L, 2)).thenReturn(List.of());
        service.list(9, true, 1, cursor);
        verify(repo).listOwned(9, true, T, 55L, 2);
    }

    @Test
    void invalidCursorIsRejectedBeforeQuerying() {
        assertThatThrownBy(() -> service.list(7, false, 10, "!!"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST));
        verify(repo, org.mockito.Mockito.never()).listOwned(anyLong(), anyBoolean(), any(), any(), anyInt());
    }

    @Test
    void storedDataErrorBecomesInternalErrorInsteadOfSkippingTheRow() {
        AlertRepository.AlertRow bad = new AlertRepository.AlertRow(5, "DAILY_BUDGET_EXCEEDED", LocalDate.EPOCH, "m",
                null, "{\"spent\":1}", false, T, false, false, false);
        when(repo.listOwned(eq(7L), eq(false), isNull(), isNull(), eq(11))).thenReturn(List.of(budget(6, T), bad));
        assertThatThrownBy(() -> service.list(7, false, 10, null))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.INTERNAL_ERROR));
    }

    @Test
    void extraRowBeyondTheLimitIsNotValidated() {
        AlertRepository.AlertRow badExtra = new AlertRepository.AlertRow(5, "DAILY_BUDGET_EXCEEDED", LocalDate.EPOCH,
                "m", null, null, false, T.minusSeconds(1), false, false, false);
        when(repo.listOwned(7, false, null, null, 2)).thenReturn(List.of(budget(6, T), badExtra));
        AlertPage page = service.list(7, false, 1, null);
        assertThat(page.items()).hasSize(1);
        assertThat(page.hasNext()).isTrue();
    }

    @Test
    void markReadSucceedsForOneRowAndIs404ForZeroRows() {
        when(repo.markRead(7, 31)).thenReturn(1);
        service.markRead(7, 31);
        verify(repo).markRead(7, 31);

        when(repo.markRead(7, 32)).thenReturn(0);
        assertThatThrownBy(() -> service.markRead(7, 32))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
    }

    @Test
    void unreadOnlyAcceptsOnlyLowercaseTrueAndFalse() {
        assertThat(AlertController.unreadOnly(null)).isFalse();
        assertThat(AlertController.unreadOnly("false")).isFalse();
        assertThat(AlertController.unreadOnly("true")).isTrue();
        for (String v : new String[] {"", "yes", "on", "1", "0", "TRUE", "False", " true"}) {
            assertThatThrownBy(() -> AlertController.unreadOnly(v)).as(v)
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST));
        }
    }
}

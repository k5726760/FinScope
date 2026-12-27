package com.soloproject.backend.notice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.notice.dto.NoticeRequest;

/**
 * 단위 테스트 (PX X8 D6, SPEC §10.6·§10.7 Q6): 제목 1~100자·본문 1~5,000자를 유니코드 코드 포인트로 세고(DB char_length와 같은 기준),
 * 공백만·NUL·짝 없는 서로게이트는 400, HTML 문자는 그대로 둔다. 기간은 초 단위로 버린 값으로 종료 > 시작(DB ck_notices_period와 같은 비교).
 * DB와의 일치는 {@code NoticeAdminApiIntegrationTest}·{@code SchemaConstraintTest$Notices}가 실제 PostgreSQL로 확인한다.
 */
class NoticeInputUnitTest {

    /** U+1F600(서로게이트 쌍, UTF-16 길이 2, 코드 포인트 1) */
    static final String EMOJI = new String(Character.toChars(0x1F600));

    private static NoticeRequest req(String title, String body) {
        return new NoticeRequest(title, body, null, null, null);
    }

    private static List<FieldErrorDetail> errors(NoticeRequest r) {
        ApiException e = catchThrowableOfType(ApiException.class, () -> NoticeInput.from(r));
        assertThat(e).as(String.valueOf(r)).isNotNull();
        assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
        return e.errors();
    }

    private static List<String> fields(NoticeRequest r) {
        return errors(r).stream().map(FieldErrorDetail::field).toList();
    }

    @Test
    void titleAndBodyLengthBoundariesCountCodePoints() {
        assertThat(NoticeInput.from(req("가".repeat(100), "b".repeat(5000))).title()).hasSize(100);
        assertThat(fields(req("가".repeat(101), "b"))).containsExactly("title");
        assertThat(fields(req("t", "b".repeat(5001)))).containsExactly("body");
        // 이모지 100개 = 코드 포인트 100(UTF-16 200) → 허용, 101개 → 400
        NoticeInput emoji = NoticeInput.from(req(EMOJI.repeat(100), EMOJI.repeat(5000)));
        assertThat(emoji.title().length()).isEqualTo(200);
        assertThat(fields(req(EMOJI.repeat(101), "b"))).containsExactly("title");
        assertThat(fields(req("t", EMOJI.repeat(5001)))).containsExactly("body");
        assertThat(NoticeInput.from(req("a", "b")).body()).isEqualTo("b");   // 최소 1자
    }

    @Test
    void missingEmptyAndBlankValuesAreRejected() {
        assertThat(fields(req(null, null))).containsExactly("title", "body");
        assertThat(fields(req("", "b"))).containsExactly("title");
        for (String blank : new String[] {" ", "   ", "\t\n", "　", " \r\n "}) {
            assertThat(fields(req(blank, "b"))).as("[" + blank + "]").containsExactly("title");
            assertThat(fields(req("t", blank))).as("[" + blank + "]").containsExactly("body");
        }
        assertThat(errors(req(" ", "b")).getFirst().reason()).isEqualTo("must not be blank");
        assertThat(NoticeInput.from(req(" t ", "b")).title()).isEqualTo(" t ");   // 앞뒤 공백은 그대로 저장(자르지 않음)
    }

    @Test
    void nulAndUnpairedSurrogatesAreRejectedButHtmlIsKeptAsPlainText() {
        assertThat(fields(req("a\u0000b", "b"))).containsExactly("title");
        assertThat(fields(req("t", "\uD83D"))).containsExactly("body");
        assertThat(fields(req("t", "x\uDE00y"))).containsExactly("body");
        String html = "<script>alert(1)</script><b>&amp;</b>";
        NoticeInput in = NoticeInput.from(req(html, html));
        assertThat(in.title()).isEqualTo(html);
        assertThat(in.body()).isEqualTo(html);
    }

    @Test
    void pinnedDefaultsToFalse() {
        assertThat(NoticeInput.from(req("t", "b")).pinned()).isFalse();
        assertThat(NoticeInput.from(new NoticeRequest("t", "b", false, null, null)).pinned()).isFalse();
        assertThat(NoticeInput.from(new NoticeRequest("t", "b", true, null, null)).pinned()).isTrue();
    }

    @Test
    void periodErrorsUseThePublishPeriodTermShownOnTheScreen() {
        OffsetDateTime start = OffsetDateTime.of(2026, 12, 12, 9, 0, 0, 0, ZoneOffset.ofHours(9));
        FieldErrorDetail order = errors(new NoticeRequest("t", "b", null, start, start)).getFirst();
        assertThat(order.field()).isEqualTo("publishEndsAt");
        assertThat(order.reason()).isEqualTo("must be after publishStartsAt");
        assertThat(order.message()).isEqualTo("공개 종료 시각은 공개 시작 시각보다 뒤여야 합니다. (초 단위로 비교합니다)");

        OffsetDateTime tooOld = OffsetDateTime.of(1969, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        List<FieldErrorDetail> range = errors(new NoticeRequest("t", "b", null, tooOld, tooOld));
        assertThat(range).extracting(FieldErrorDetail::field).containsExactly("publishStartsAt", "publishEndsAt");
        assertThat(range.get(0).message()).startsWith("공개 시작 시각");
        assertThat(range.get(1).message()).startsWith("공개 종료 시각");
    }

    @Test
    void periodMustEndAfterStartComparedAtSecondPrecision() {
        OffsetDateTime start = OffsetDateTime.of(2026, 12, 12, 9, 0, 0, 0, ZoneOffset.ofHours(9));
        NoticeInput ok = NoticeInput.from(new NoticeRequest("t", "b", null, start, start.plusSeconds(1)));
        assertThat(ok.publishStartsAt()).isEqualTo(Instant.parse("2026-12-12T00:00:00Z"));
        assertThat(ok.publishEndsAt()).isEqualTo(Instant.parse("2026-12-12T00:00:01Z"));
        assertThat(fields(new NoticeRequest("t", "b", null, start, start))).containsExactly("publishEndsAt");
        assertThat(fields(new NoticeRequest("t", "b", null, start, start.minusSeconds(1)))).containsExactly("publishEndsAt");
        // 초 미만은 버린다: 같은 초 안의 두 시각은 같은 값 → 400
        assertThat(fields(new NoticeRequest("t", "b", null, start.plusNanos(100_000_000), start.plusNanos(900_000_000))))
                .containsExactly("publishEndsAt");
        // 한쪽만 있으면 순서 검사 없음
        assertThat(NoticeInput.from(new NoticeRequest("t", "b", null, start, null)).publishEndsAt()).isNull();
        assertThat(NoticeInput.from(new NoticeRequest("t", "b", null, null, start)).publishStartsAt()).isNull();
        // 다른 오프셋도 같은 순간으로 비교
        assertThat(fields(new NoticeRequest("t", "b", null, start, start.withOffsetSameInstant(ZoneOffset.UTC))))
                .containsExactly("publishEndsAt");
    }

    @Test
    void timesOutsideTheSupportedYearsAreRejected() {
        OffsetDateTime far = OffsetDateTime.of(10000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        OffsetDateTime old = OffsetDateTime.of(1969, 12, 31, 23, 59, 59, 0, ZoneOffset.UTC);
        assertThat(fields(new NoticeRequest("t", "b", null, old, null))).containsExactly("publishStartsAt");
        assertThat(fields(new NoticeRequest("t", "b", null, null, far))).containsExactly("publishEndsAt");
    }

    @Test
    void nullBodyIsRejected() {
        assertThat(fields(null)).containsExactly("body");
    }
}

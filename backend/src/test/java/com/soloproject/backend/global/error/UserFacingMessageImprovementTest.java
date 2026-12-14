package com.soloproject.backend.global.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.importbatch.ImportErrorMessages;
import com.soloproject.backend.profile.ProfileService;
import com.soloproject.backend.runway.RunwayAssumptions;
import com.soloproject.backend.transaction.TransactionService;

import tools.jackson.databind.json.JsonMapper;

/**
 * 사용자 문구 개선 (2026-12-04 P6-7d 개선 F1·F4·F6·F8·F10·F11·F12·F13) — 단위, Spring·DB 없음.
 * 상태 코드·오류 코드·reason은 바꾸지 않고 사용자에게 보이는 message만 바꿨다. 실제 HTTP 응답은 각 통합 테스트가 확인한다.
 */
class UserFacingMessageImprovementTest {

    @Test
    void f1UnauthorizedMessageIsLoginRequiredAndCredentialsMessageIsUnchanged() {
        assertThat(ErrorCode.UNAUTHORIZED.defaultMessage()).isEqualTo("로그인이 필요합니다.");
        assertThat(ErrorCode.UNAUTHORIZED.status().value()).isEqualTo(401);
        assertThat(ErrorCode.INVALID_CREDENTIALS.defaultMessage()).isEqualTo("이메일 또는 비밀번호가 올바르지 않습니다.");
    }

    @Test
    void f4ProfileNotFoundHasItsOwnMessageWhileOther404sKeepTheCommonOne() {
        assertThat(ProfileService.PROFILE_NOT_FOUND_MESSAGE).isEqualTo("등록된 재무 프로필이 없습니다.");
        assertThat(ErrorCode.RESOURCE_NOT_FOUND.defaultMessage()).isEqualTo("리소스를 찾을 수 없습니다.");
        ApiException e = new ApiException(ErrorCode.RESOURCE_NOT_FOUND, ProfileService.PROFILE_NOT_FOUND_MESSAGE);
        assertThat(e.errorCode().status().value()).isEqualTo(404);
    }

    @Test
    void f6PayCycleMessagesUseKoreanNames() {
        assertThat(InputErrorMessages.payCycleValues())
                .isEqualTo("급여 주기는 매월 지급, 2주마다 지급, 매주 지급, 근무일마다 지급, 정기 소득 없음, 비정기 소득 중 하나를 선택해 주세요.");
        assertThat(InputErrorMessages.requiredForCycle(InputErrorMessages.label("payday"), "MONTHLY"))
                .isEqualTo("급여 주기가 매월 지급이면 급여일을 입력해 주세요.");
        assertThat(InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("payAnchorDate"), "MONTHLY"))
                .isEqualTo("급여 주기가 매월 지급이면 기준 지급일을 비워 주세요.");
        assertThat(InputErrorMessages.requiredForCycle(InputErrorMessages.label("payAnchorDate"), "BIWEEKLY"))
                .isEqualTo("급여 주기가 2주마다 지급이면 기준 지급일을 입력해 주세요.");
        // F14 (2026-12-08): BIWEEKLY payday 문구만 변경
        assertThat(InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("payday"), "BIWEEKLY"))
                .isEqualTo("급여를 2주마다 받는 경우 급여일을 비워 주세요.");
        // 다른 enum 필드는 기존 안내(요청값 나열)를 그대로 쓴다
        assertThat(InputErrorMessages.allowedValues("거래 유형", java.util.List.of("INCOME", "EXPENSE")))
                .contains("INCOME").contains("EXPENSE");
    }

    @Test
    void f6RunwayAssumptionPayCycleUsesTheSameMessage() {
        ApiException e = catchThrowableOfType(ApiException.class,
                () -> RunwayAssumptions.parse(JsonMapper.builder().build().readTree("{\"payCycle\":\"YEARLY\"}")));
        FieldErrorDetail d = e.errors().getFirst();
        assertThat(d.field()).isEqualTo("payCycle");
        assertThat(d.reason()).isEqualTo("must be MONTHLY or BIWEEKLY");   // reason은 그대로
        assertThat(d.message()).isEqualTo("급여 주기는 매월 지급, 2주마다 지급, 매주 지급, 근무일마다 지급, 정기 소득 없음, 비정기 소득 중 하나를 선택해 주세요.");
    }

    @Test
    void f8SourceTypeMessageUsesDisplayNames() {
        assertThat(ImportErrorMessages.SOURCE_TYPE)
                .isEqualTo("데이터 유형은 캐글 샘플 데이터 또는 국내 카드 데이터 중 하나를 선택해 주세요.");
    }

    @Test
    void f10IncomeLabelAndExamples() {
        assertThat(InputErrorMessages.label("requestedMonthlyIncome")).isEqualTo("변경할 월 소득");
        assertThat(InputErrorMessages.amountFormat("변경할 월 소득"))
                .isEqualTo("변경할 월 소득은 따옴표·소수점·지수 표기 없이 숫자만 입력해 주세요. (예: 3200000)");
        assertThat(InputErrorMessages.date(InputErrorMessages.label("balanceAsOf")))
                .isEqualTo("잔액 기준일은 YYYY-MM-DD 형식의 날짜로 입력해 주세요. (예: 2026-12-03)");
    }

    @Test
    void f11KeyReuseMessageIsShared() {
        assertThat(ErrorCode.IDEMPOTENCY_KEY_REUSED.defaultMessage())
                .isEqualTo("이전 요청과 내용이 달라 처리할 수 없습니다. 입력 내용을 확인한 후 다시 시도해 주세요.");
        assertThat(ErrorCode.IDEMPOTENCY_KEY_REUSED.status().value()).isEqualTo(409);
    }

    @Test
    void f12ConcurrentModificationMessagesForUpdateAndDelete() {
        assertThat(ErrorCode.CONCURRENT_MODIFICATION.defaultMessage())
                .isEqualTo("최신 데이터와 일치하지 않아 수정할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요.");
        assertThat(TransactionService.CONCURRENT_DELETE_MESSAGE)
                .isEqualTo("최신 데이터와 일치하지 않아 삭제할 수 없습니다. 최신 정보를 다시 조회한 후 시도해 주세요.");
    }

    @Test
    void f13CsvTransactionMessage() {
        assertThat(ErrorCode.TRANSACTION_NOT_EDITABLE.defaultMessage())
                .isEqualTo("파일로 가져온 거래는 거래 정보를 수정하거나 삭제할 수 없습니다. 지출 분류는 변경할 수 있습니다.");
    }
}

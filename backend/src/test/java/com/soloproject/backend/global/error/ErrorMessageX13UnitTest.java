package com.soloproject.backend.global.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.importbatch.ImportQueryService;
import com.soloproject.backend.notice.NoticeQueryService;
import com.soloproject.backend.transaction.TransactionService;

/**
 * X13 오류 문구 개선 7건 (2026-12-15 사용자 승인) — 단위, Spring·DB 없음.
 * 사용자에게 보이는 message만 바꿨고 상태 코드·오류 코드·field·reason은 그대로다. 공통 기본 문구(RESOURCE_NOT_FOUND·FORBIDDEN·
 * INVALID_REQUEST)도 그대로다. 실제 HTTP 응답은 {@code ErrorMessageX13IntegrationTest}와 각 통합 테스트가 확인한다.
 */
class ErrorMessageX13UnitTest {

    @Test
    void lastAdminAndInsufficientDataMessagesChangedButStatusAndCodeAreKept() {
        assertThat(ErrorCode.LAST_ADMIN_REQUIRED.defaultMessage())
                .isEqualTo("관리자는 최소 1명 필요합니다. 다른 사용자에게 관리자 권한을 부여한 후 다시 시도해 주세요.");
        assertThat(ErrorCode.LAST_ADMIN_REQUIRED.status().value()).isEqualTo(409);
        assertThat(ErrorCode.INSUFFICIENT_TRANSACTION_DATA.defaultMessage())
                .isEqualTo("분석을 하려면 최소 30일의 거래 데이터가 필요합니다.");
        assertThat(ErrorCode.INSUFFICIENT_TRANSACTION_DATA.status().value()).isEqualTo(422);
    }

    @Test
    void specificMessagesAreSeparateFromTheCommonDefaults() {
        assertThat(ErrorCode.ADMIN_REQUIRED_MESSAGE).isEqualTo("관리자 권한이 필요한 기능입니다.");
        assertThat(NoticeQueryService.NOTICE_NOT_FOUND_MESSAGE).isEqualTo("공지사항을 찾을 수 없습니다.");
        assertThat(TransactionService.TRANSACTION_NOT_FOUND_MESSAGE).isEqualTo("거래 내역을 찾을 수 없습니다.");
        assertThat(ImportQueryService.IMPORT_NOT_FOUND_MESSAGE).isEqualTo("업로드 내역을 찾을 수 없습니다.");

        // 공통 기본 문구는 그대로
        assertThat(ErrorCode.RESOURCE_NOT_FOUND.defaultMessage()).isEqualTo("요청한 정보를 찾을 수 없습니다.");
        assertThat(ErrorCode.RESOURCE_NOT_FOUND.status().value()).isEqualTo(404);
        assertThat(ErrorCode.FORBIDDEN.defaultMessage()).isEqualTo("이 기능을 사용할 권한이 없습니다.");
        assertThat(ErrorCode.FORBIDDEN.status().value()).isEqualTo(403);
        assertThat(ErrorCode.INVALID_REQUEST.defaultMessage()).isEqualTo("입력값이 올바르지 않습니다.");
        assertThat(ErrorCode.INVALID_REQUEST.status().value()).isEqualTo(400);
    }

    @Test
    void irregularPaydayHasItsOwnMessageAndOtherCycleFieldMessagesAreUnchanged() {
        assertThat(InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("payday"), "IRREGULAR"))
                .isEqualTo("비정기 소득이면 지급일을 입력하지 말아 주세요.");
        // 같은 템플릿의 다른 필드·주기는 그대로
        assertThat(InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("payAnchorDate"), "IRREGULAR"))
                .isEqualTo("지급 주기가 비정기 소득이면 기준 지급일을 비워 주세요.");
        assertThat(InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("workDays"), "IRREGULAR"))
                .isEqualTo("지급 주기가 비정기 소득이면 근무 요일을 비워 주세요.");
        assertThat(InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("payday"), "NONE"))
                .isEqualTo("지급 주기가 정기 소득 없음이면 지급일을 비워 주세요.");
        assertThat(InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("payday"), "WEEKLY"))
                .isEqualTo("지급 주기가 매주 지급이면 지급일을 비워 주세요.");
        assertThat(InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("payday"), "BIWEEKLY"))
                .isEqualTo("2주마다 지급받는 경우 지급일을 비워 주세요.");
        assertThat(InputErrorMessages.mustBeEmptyForCycle(InputErrorMessages.label("expectedMonthlyIncome"), "MONTHLY"))
                .isEqualTo("지급 주기가 매월 지급이면 예상 월 소득을 비워 주세요.");
    }
}

package com.soloproject.backend.global.error;

import com.soloproject.backend.global.error.ErrorResponse.FieldErrorDetail;
import com.soloproject.backend.global.money.MoneyRounding;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * 입력 검증 오류의 사용자용 한국어 문구 (2026-12-03 P6-7d 개선 WU-A, 결정 D1·D3: Java 공통 상수표).
 * <ul>
 *   <li>최상위 {@code message}: {@link #topMessage}가 오류 유형({@link InputErrorKind})으로 정한다.</li>
 *   <li>{@code errors[].message}: 아래 문구 함수. 사용자 입력 원문·Java 타입·Jackson 메시지를 넣지 않는다.</li>
 *   <li>기계 판독용 {@code reason}은 이 클래스가 만들지 않는다(호출하는 곳이 기존 값을 그대로 넘긴다, D2).</li>
 * </ul>
 * 금액 범위는 {@link MoneyRounding#MAX_INPUT_AMOUNT}와 필드별 최솟값({@link #AMOUNT_MIN})을 쓴다(API §1.2).
 */
public final class InputErrorMessages {

    /** 기존 일반 문구 (분류할 수 없는 입력 오류, 유형 없는 기존 오류) */
    public static final String GENERIC = ErrorCode.INVALID_REQUEST.defaultMessage();

    /**
     * 정수 금액 필드의 업무상 최솟값 (API §1.2 표). 최댓값은 모두 {@link MoneyRounding#MAX_INPUT_AMOUNT}.
     * 거래 금액만 1원, 나머지는 0원. DTO의 {@code @Min}과 같아야 한다(단위 테스트가 대조한다).
     */
    public static final Map<String, Long> AMOUNT_MIN = Map.of(
            "currentBalance", 0L, "payAmount", 0L, "targetSavings", 0L, "amount", 1L, "newMonthlyIncome", 0L,
            "expectedMonthlyIncome", 0L);

    /** 필드 한국어 표시명 (설계 문서 §3.5, 2026-12-03 사용자 지정 표 + 실제 필드 확인으로 추가한 이름) */
    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("email", "이메일"),
            Map.entry("password", "비밀번호"),
            // 비밀번호 변경 (PX X3, 2026-12-10 사용자 확정)
            Map.entry("currentPassword", "현재 비밀번호"),
            Map.entry("newPassword", "새 비밀번호"),
            // 비밀번호 재설정 확인 (PX X4, 2026-12-10)
            Map.entry("token", "인증 토큰"),
            Map.entry("currentBalance", "현재 잔액"),
            Map.entry("balanceAsOf", "잔액 기준일"),
            Map.entry("payAmount", "회당 지급액"),
            Map.entry("payCycle", "지급 주기"),
            Map.entry("payday", "지급일"),
            Map.entry("payAnchorDate", "기준 지급일"),
            Map.entry("workDays", "근무 요일"),   // PX X11 (DAILY)
            Map.entry("expectedMonthlyIncome", "예상 월 소득"),   // PX X12 (IRREGULAR)
            Map.entry("targetSavings", "목표 저축액"),
            Map.entry("amount", "거래 금액"),
            Map.entry("category", "거래 카테고리"),
            Map.entry("description", "거래 내용"),
            Map.entry("txType", "거래 유형"),
            Map.entry("expenseType", "지출 유형"),
            // 소득 시뮬레이션: 아직 바뀌지 않은 값을 가정하므로 "변경할 월 소득" (2026-12-04 P6-7d 개선 F10).
            // newMonthlyIncome은 이전 필드 이름으로, 지금은 IncomeRequest가 지원하지 않는 필드로 거부한다(표시명만 맞춰 둔다).
            Map.entry("newMonthlyIncome", "변경할 월 소득"),
            Map.entry("requestedMonthlyIncome", "변경할 월 소득"),
            Map.entry("cursor", "페이지 조회 기준"),
            Map.entry("limit", "조회 건수"),
            Map.entry("unreadOnly", "읽지 않은 알림만 조회"),
            // 사용자 표에 없던 실제 필드 (설계 문서에 기록)
            Map.entry("transactedOn", "거래일"),
            Map.entry("accountName", "계좌·카드 이름"),
            Map.entry("applyToSimilar", "비슷한 거래에 함께 적용"),
            Map.entry("from", "조회 시작일"),
            Map.entry("to", "조회 종료일"),
            Map.entry("isAnomaly", "이상 지출 여부"),
            Map.entry("includeExcluded", "집계 제외 거래 포함 여부"),
            Map.entry("q", "검색어"),
            Map.entry("nickname", "닉네임"),   // PY Y1
            Map.entry("body", "요청 본문"));

    private static final String FALLBACK_LABEL = "입력값";

    /**
     * IRREGULAR(비정기 소득)에 payday를 넣었을 때의 상세 문구 (2026-12-15 X13 오류 문구 개선 1-4). field·reason·코드는 그대로이고,
     * {@link #mustBeEmptyForCycle}의 다른 주기·필드 문구와 공통 INVALID_REQUEST 문구는 바꾸지 않는다.
     */
    public static final String IRREGULAR_PAYDAY_MUST_BE_EMPTY = "비정기 소득이면 지급일을 입력하지 말아 주세요.";

    private InputErrorMessages() {
    }

    // ================================================================== 최상위 문구

    /**
     * 오류 목록의 최상위 문구. 유형이 하나면 그 유형 문구, 서로 다르면 "입력값을 확인해 주세요.", 하나라도 유형이 없으면(분류 불가·기존 형태)
     * 기존 일반 문구를 쓴다. 유형을 추측하지 않는다.
     */
    public static String topMessage(List<FieldErrorDetail> errors) {
        if (errors == null || errors.isEmpty()) {
            return GENERIC;
        }
        Set<InputErrorKind> kinds = EnumSet.noneOf(InputErrorKind.class);
        for (FieldErrorDetail e : errors) {
            if (e.kind() == null) {
                return GENERIC;
            }
            kinds.add(e.kind());
        }
        return kinds.size() == 1 ? kinds.iterator().next().topMessage() : InputErrorKind.MIXED_MESSAGE;
    }

    // ================================================================== 표시명·조사

    /** 필드 표시명. 표에 없으면 {@code null} */
    public static String labelOrNull(String field) {
        return field == null ? null : LABELS.get(field);
    }

    /** 필드 표시명. 표에 없으면 "입력값" */
    public static String label(String field) {
        String l = labelOrNull(field);
        return l == null ? FALLBACK_LABEL : l;
    }

    /** 받침이 있으면 {@code withBatchim}, 없으면 {@code without}을 붙인다 (예: 은/는, 을/를) */
    static String josa(String word, String withBatchim, String without) {
        char last = word.charAt(word.length() - 1);
        boolean batchim = last >= 0xAC00 && last <= 0xD7A3 && (last - 0xAC00) % 28 != 0;
        return word + (batchim ? withBatchim : without);
    }

    private static String topic(String label) {
        return josa(label, "은", "는");
    }

    private static String object(String label) {
        return josa(label, "을", "를");
    }

    static String won(long amount) {
        return String.format("%,d원", amount);
    }

    // ================================================================== 문구

    public static String required(String label) {
        return object(label) + " 입력해 주세요.";
    }

    public static String requiredNotBlank(String label) {
        return object(label) + " 입력해 주세요. 비어 있거나 공백만 있는 값은 사용할 수 없습니다.";
    }

    /** 금액 형식 오류. 예시는 문장 뒤 괄호로 안내한다 (2026-12-04 P6-7d 개선 F10) */
    public static String amountFormat(String label) {
        return topic(label) + " 따옴표·소수점·지수 표기 없이 숫자만 입력해 주세요. (예: 3200000)";
    }

    public static String amountRange(String label, long min) {
        return topic(label) + " " + won(min) + " 이상 " + won(MoneyRounding.MAX_INPUT_AMOUNT) + " 이하로 입력해 주세요.";
    }

    public static String intRange(String label, long min, long max, String unit) {
        return topic(label) + " " + min + unit + " 이상 " + max + unit + " 이하로 입력해 주세요.";
    }

    public static String atLeast(String label, long min) {
        return topic(label) + " " + min + " 이상으로 입력해 주세요.";
    }

    public static String atMost(String label, long max) {
        return topic(label) + " " + max + " 이하로 입력해 주세요.";
    }

    /** 문자열 길이 (글자 수). {@code max < 0}이면 상한 없음, {@code min <= 0}이면 하한 없음 */
    public static String length(String label, int min, int max) {
        if (min > 0 && max >= 0) {
            return topic(label) + " " + min + "자 이상 " + max + "자 이하로 입력해 주세요.";
        }
        if (max >= 0) {
            return topic(label) + " " + max + "자 이하로 입력해 주세요.";
        }
        return topic(label) + " " + min + "자 이상으로 입력해 주세요.";
    }

    /** 컬렉션 크기 (항목 수). 규칙은 {@link #length}와 같다 */
    public static String count(String label, int min, int max) {
        if (min > 0 && max >= 0) {
            return topic(label) + " " + min + "개 이상 " + max + "개 이하로 입력해 주세요.";
        }
        if (max >= 0) {
            return topic(label) + " " + max + "개 이하로 입력해 주세요.";
        }
        return topic(label) + " " + min + "개 이상으로 입력해 주세요.";
    }

    public static String utf8Bytes(String label, int maxBytes) {
        return topic(label) + " UTF-8 기준 " + maxBytes + "바이트 이하로 입력해 주세요.";
    }

    public static String email() {
        return "이메일을 name@example.com 같은 형식으로 입력해 주세요.";
    }

    /** 날짜 형식 오류. 예시는 금액과 같이 문장 뒤 괄호로 안내한다 (F10) */
    public static String date(String label) {
        return topic(label) + " YYYY-MM-DD 형식의 날짜로 입력해 주세요. (예: 2026-12-03)";
    }

    public static String notFuture(String label) {
        return topic(label) + " 오늘(한국 시간) 또는 그 이전 날짜로 입력해 주세요.";
    }

    public static String allowedValues(String label, List<String> values) {
        return topic(label) + " " + String.join(", ", values) + " 중 하나로 입력해 주세요.";
    }

    public static String booleanValue(String label) {
        return label + " 값은 true 또는 false로 입력해 주세요.";
    }

    public static String integerFormat(String label) {
        return topic(label) + " 정수로 입력해 주세요.";
    }

    public static String typeFormat(String label) {
        return label + "의 입력 형식이 올바르지 않습니다.";
    }

    public static String unsupportedField() {
        return "이 요청에서 지원하지 않는 입력 항목입니다.";
    }

    public static String unsupportedOrReadOnlyField() {
        return "이 요청에서 지원하지 않거나 수정할 수 없는 입력 항목입니다.";
    }

    public static String jsonObject() {
        return "요청 본문은 JSON 객체({ ... })로 보내 주세요.";
    }

    public static String cursor() {
        return "목록을 이어서 불러올 수 없습니다. 페이지를 새로고침한 뒤 다시 조회해 주세요.";
    }

    /**
     * 급여 주기 지원하지 않는 값 (2026-12-04 P6-7d 개선 F6, PX X11 U1에서 다섯 유형, X12에서 여섯 유형으로 바꿨다). 요청값·DB·enum은
     * 영문 값 그대로이고 사용자 문구에만 한국어 이름을 쓴다. 기계 판독용 reason("must be MONTHLY or BIWEEKLY")은 기존 호환용
     * 계약이라 바꾸지 않는다(실제 허용값 목록이 아니다). 다른 enum 필드는 {@link #allowedValues}를 그대로 쓴다.
     */
    public static String payCycleValues() {
        return "지급 주기는 " + payCycleName("MONTHLY") + ", " + payCycleName("BIWEEKLY") + ", " + payCycleName("WEEKLY")
                + ", " + payCycleName("DAILY") + ", " + payCycleName("NONE") + ", " + payCycleName("IRREGULAR")
                + " 중 하나를 선택해 주세요.";
    }

    /** 급여 주기 요청값의 사용자 표시 이름 (F6, X11 U1). 모르는 값은 그대로 돌려준다(호출하는 곳은 검증을 통과한 값만 넘긴다) */
    static String payCycleName(String cycle) {
        return switch (cycle) {
            case "MONTHLY" -> "매월 지급";
            case "BIWEEKLY" -> "2주마다 지급";
            case "WEEKLY" -> "매주 지급";
            case "DAILY" -> "근무일마다 지급";
            case "NONE" -> "정기 소득 없음";
            case "IRREGULAR" -> "비정기 소득";
            default -> cycle;
        };
    }

    /** 근무 요일 값 오류 (PX X11 U6): 목록 밖 값·중복·빈 배열·8개 이상 */
    public static String workDaysValues() {
        return "근무 요일은 MON, TUE, WED, THU, FRI, SAT, SUN 중에서 겹치지 않게 1~7개를 선택해 주세요.";
    }

    /** 급여 주기 조합: 이 주기에서는 금액이 0이어야 함 (PX X11 U3 NONE의 payAmount, X12 IRREGULAR의 payAmount·NONE 대상 소득 시뮬레이션) */
    public static String mustBeZeroForCycle(String label, String cycle) {
        return "지급 주기가 " + payCycleName(cycle) + "이면 " + object(label) + " 0으로 입력해 주세요.";
    }

    /**
     * 소득 시뮬레이션: 현재 지급 일정이 없는(NONE·IRREGULAR) 프로필에서 소득 유형 없이 0보다 큰 월 소득을 요청함 (PX X11 U2, X12 V4).
     * X12에서 요청에 소득 유형을 함께 보낼 수 있게 되어 X11 문구("정기 소득 유형을 먼저 등록해 주세요.")를 의도적으로 바꿨다(사용자 승인).
     */
    public static String payScheduleRequired() {
        return "변경할 소득 유형을 함께 입력해 주세요.";
    }

    /** 급여 주기 조합: 이 주기에서 필요한 필드가 없음 (주기는 한국어 이름으로 안내, F6) */
    public static String requiredForCycle(String label, String cycle) {
        return "지급 주기가 " + payCycleName(cycle) + "이면 " + object(label) + " 입력해 주세요.";
    }

    /**
     * 급여 주기 조합: 이 주기에서는 넣을 수 없는 필드에 값이 있음 (주기는 한국어 이름으로 안내, F6).
     * BIWEEKLY(호출하는 곳은 payday뿐)는 "급여를 2주마다 받는 경우"로 안내했다(2026-12-08 F14). P7-11C2에서 화면 용어(지급 주기·지급일)에 맞춰 "2주마다 지급받는 경우"로 바꿨다.
     */
    public static String mustBeEmptyForCycle(String label, String cycle) {
        if ("IRREGULAR".equals(cycle) && label("payday").equals(label)) {
            return IRREGULAR_PAYDAY_MUST_BE_EMPTY;   // 2026-12-15 X13 오류 문구 개선 1-4: IRREGULAR의 payday만
        }
        if ("BIWEEKLY".equals(cycle)) {
            return "2주마다 지급받는 경우 " + object(label) + " 비워 주세요.";
        }
        return "지급 주기가 " + payCycleName(cycle) + "이면 " + object(label) + " 비워 주세요.";
    }

    public static String requiredWhenCycleChanges(String label) {
        return "지급 주기를 바꾸면 새 주기에 필요한 " + object(label) + " 함께 입력해 주세요.";
    }

    public static String categoryList() {
        return "거래 카테고리는 목록에 있는 값으로 선택해 주세요.";
    }

    public static String descriptionLetterOrDigit() {
        return "거래 내용에는 글자나 숫자가 하나 이상 있어야 합니다.";
    }

    // ================================================================== 비밀번호 (회원가입만 상세 안내)

    /*
     * 회원가입 비밀번호 (2026-12-03 P6-7d 개선 WU-A 보완, 사용자 승인): 8~20자, 영문·숫자·특수문자(공백 제외 출력 가능한 ASCII).
     * 사용자에게는 실제 허용 조건만 안내하고 내부 안전장치(UTF-8 72바이트) 같은 구현 정보는 안내하지 않는다.
     */

    /** 회원가입 비밀번호 최소 글자 수 미달 */
    public static String signupPasswordMinLength(int minChars) {
        return "비밀번호는 " + minChars + "자 이상으로 입력해 주세요.";
    }

    /** 회원가입 비밀번호 최대 글자 수 초과 */
    public static String signupPasswordMaxLength(int maxChars) {
        return "비밀번호는 " + maxChars + "자 이하로 입력해 주세요.";
    }

    /** 회원가입 비밀번호 허용 문자 밖(한글·이모지·공백·탭·줄바꿈·그 밖 유니코드). 공백도 같은 문구를 쓴다 */
    public static String signupPasswordChars() {
        return "비밀번호는 영문, 숫자, 특수문자만 사용할 수 있습니다.";
    }

    /** 회원가입 비밀번호 내부 안전장치(바이트 한도) 위반: 내부 정보 없이 실제 허용 조건을 안내한다 */
    public static String signupPasswordPolicy(int minChars, int maxChars) {
        return "영문, 숫자, 특수문자를 사용하여 " + minChars + "~" + maxChars + "자로 입력해 주세요.";
    }

    /** 로그인 비밀번호의 필수 외 검증 위반: 허용 조건을 노출하지 않는다 (1-B) */
    public static String loginPasswordGeneric() {
        return "비밀번호를 다시 확인해 주세요.";
    }

    /*
     * 비밀번호 변경의 새 비밀번호 (PX X3, 2026-12-10 사용자 확정): 회원가입과 같은 규칙·문구 구조이고 필드 표현만 "새 비밀번호는 …"이다.
     * 회원가입 문구("비밀번호는 …")는 바꾸지 않는다. 현재 비밀번호에는 로그인처럼 허용 조건을 안내하지 않는다.
     */

    /** 새 비밀번호 최소 글자 수 미달 */
    public static String newPasswordMinLength(int minChars) {
        return "새 비밀번호는 " + minChars + "자 이상으로 입력해 주세요.";
    }

    /** 새 비밀번호 최대 글자 수 초과 */
    public static String newPasswordMaxLength(int maxChars) {
        return "새 비밀번호는 " + maxChars + "자 이하로 입력해 주세요.";
    }

    /** 새 비밀번호 허용 문자 밖(한글·공백 등) */
    public static String newPasswordChars() {
        return "새 비밀번호는 영문, 숫자, 특수문자만 사용할 수 있습니다.";
    }

    /** 새 비밀번호 내부 안전장치(바이트 한도) 위반: 내부 정보 없이 실제 허용 조건을 안내한다 */
    public static String newPasswordPolicy(int minChars, int maxChars) {
        return "새 비밀번호는 영문, 숫자, 특수문자를 사용하여 " + minChars + "~" + maxChars + "자로 입력해 주세요.";
    }

    /** 새 비밀번호가 현재 비밀번호와 같음 (reason {@code must differ from the current password}) */
    public static String newPasswordSameAsCurrent() {
        return "현재 비밀번호와 다른 비밀번호를 입력해 주세요.";
    }

    // ================================================================== 닉네임 (PY Y1, 2026-12-16 Y0 확정 문구, SPEC §11.2)

    /** {@code PATCH /api/v1/me}에서 nickname 필드를 보내지 않음 (reason {@code must be present}) */
    public static String nicknameMissing() {
        return "변경할 닉네임을 입력해 주세요.";
    }

    /** 문자열·null이 아닌 JSON 값 (reason {@code must be a string}) */
    public static String nicknameNotString() {
        return "닉네임을 올바른 형식으로 입력해 주세요.";
    }

    /** 앞뒤 공백을 지운 뒤에도 중간에 공백이 있음 (reason {@code must not contain spaces}) */
    public static String nicknameSpaces() {
        return "닉네임 중간에는 공백을 사용할 수 없습니다.";
    }

    /** 코드 포인트 기준 길이 밖 (reason {@code must be between 2 and 12 characters}) */
    public static String nicknameLength(int min, int max) {
        return "닉네임은 " + min + "~" + max + "자로 입력해 주세요.";
    }

    /** 허용 문자 밖 (reason {@code must contain only Korean, letters, digits, '_' or '-'}) */
    public static String nicknameChars() {
        return "닉네임에는 한글, 영문, 숫자, 밑줄(_), 하이픈(-)만 사용할 수 있습니다.";
    }

    /** 예약어 (reason {@code is reserved}). 어떤 예약어에 걸렸는지 알려 주지 않는다 */
    public static String nicknameReserved() {
        return "사용할 수 없는 닉네임입니다. 다른 닉네임을 입력해 주세요.";
    }

    // ================================================================== JsonNode 금액 검사 (파서 공용)

    /**
     * JsonNode 금액 값 검사 (런웨이·급여 시뮬레이션·거래 수정). 판정 집합은 기존과 같다(정수 토큰이고 Long 범위 안이며 [min, 최댓값]).
     * 정수 토큰이 아니면 FORMAT, 정수지만 Long 밖·범위 밖이면 RANGE. 통과하면 {@code null}.
     *
     * @param reason 기존 기계 판독용 사유 (형식·범위 모두 같은 값, 바꾸지 않는다)
     */
    public static FieldErrorDetail amountError(String field, JsonNode n, long min, String reason) {
        if (!n.isIntegralNumber()) {
            return FieldErrorDetail.of(field, reason, InputErrorKind.FORMAT, amountFormat(label(field)));
        }
        if (!n.canConvertToLong() || n.longValue() < min || n.longValue() > MoneyRounding.MAX_INPUT_AMOUNT) {
            return FieldErrorDetail.of(field, reason, InputErrorKind.RANGE, amountRange(label(field), min));
        }
        return null;
    }
}

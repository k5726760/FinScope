package com.soloproject.backend.outbox;

/**
 * 분석 단계 처리기 계약 (SPEC §3.0 파이프라인, AGENTS §2, P5 5-3). 이벤트 종류마다 하나만 등록한다.
 * 처리기가 없는 종류의 이벤트는 relay가 선점하지 않는다 (K10). 5-3에서는 운영 처리기를 등록하지 않는다(5-4~5-6에서 추가).
 *
 * @param <P> prepare가 읽은 입력 (요청에 담을 데이터와 그때의 버전 값)
 * @param <R> call의 결과 (예: Analytics 응답)
 */
public interface StageHandler<P, R> {

    OutboxEventType type();

    /**
     * 입력을 읽는다. relay가 연 <b>읽기 전용</b>({@code REPEATABLE READ}) 트랜잭션 안에서 실행되므로 한 스냅샷으로 일관되게 읽고,
     * DB를 바꾸려 하면 실패한다. 트랜잭션은 이 메서드가 끝나면 닫힌다.
     */
    P prepare(ClaimedEvent event);

    /**
     * 외부 작업(Analytics HTTP 호출). <b>DB 트랜잭션 밖</b>에서 실행된다. 오래 걸리는 분할 호출이면 사이사이 {@code lease.extend()}를
     * 불러 선점을 연장한다(실패하면 예외가 나므로 그대로 던진다). DB를 바꾸지 않는다.
     */
    R call(ClaimedEvent event, P input, Lease lease);

    /**
     * 결과를 저장한다. relay가 연 저장 트랜잭션 안에서, outbox 행을 잠그고 토큰·만료를 확인한 <b>뒤에</b> 실행된다.
     * 잠금 순서는 SPEC §3.0(① users → ② financial_profiles → ③ transactions → ④ 그 밖)을 따른다.
     * 다음 단계·재예약 이벤트는 직접 기록하지 않고 {@link StageOutcome}으로 돌려준다. relay가 같은 트랜잭션에서 기록하고
     * 현재 이벤트를 PUBLISHED로 바꾼 뒤 커밋한다(하나라도 실패하면 전부 롤백).
     */
    StageOutcome apply(ClaimedEvent event, P input, R result);

    /** call 중 선점 연장 */
    @FunctionalInterface
    interface Lease {
        /** 연장한다. 잃었으면 {@link LeaseLostException}, 만료·상한이면 {@link StageFailure}를 던진다 */
        void extend();
    }

    /** 다른 작업자가 다시 선점했거나 이미 끝났다. 어떤 상태 변경도 하지 않고 멈춘다 */
    final class LeaseLostException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public LeaseLostException(long eventId) {
            super("lease lost: outbox id=" + eventId);
        }
    }
}

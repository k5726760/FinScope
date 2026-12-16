package com.soloproject.backend.account.withdrawal;

import java.util.function.LongConsumer;

/**
 * 테스트 전용: 다른 패키지의 통합 테스트가 {@link WithdrawalWriter}의 장애 주입·멈춤 지점을 쓰도록 한다(운영 코드는 기본값 NONE 그대로).
 * 각 테스트는 끝날 때 {@link #clear}로 되돌린다.
 */
public final class WithdrawalTestHooks {

    private WithdrawalTestHooks() {
    }

    public static void install(WithdrawalWriter writer, LongConsumer beforeAudit, LongConsumer beforeDelete, LongConsumer afterDelete) {
        writer.setFaults(new WithdrawalWriter.Faults() {
            @Override
            public void beforeAudit(long userId) {
                if (beforeAudit != null) {
                    beforeAudit.accept(userId);
                }
            }

            @Override
            public void beforeDelete(long userId) {
                if (beforeDelete != null) {
                    beforeDelete.accept(userId);
                }
            }

            @Override
            public void afterDelete(long userId) {
                if (afterDelete != null) {
                    afterDelete.accept(userId);
                }
            }
        });
    }

    public static void clear(WithdrawalWriter writer) {
        writer.setFaults(null);
    }
}

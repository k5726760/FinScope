package com.soloproject.backend.global.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.outbox.OutboxRepository;

/**
 * 단위 테스트 (PX X7, AGENTS §2 advisory 키 관리, SPEC §10.5): advisory 잠금 키가 한 클래스에 모여 있고 서로 다르며, Outbox 선점 키 값은 P5
 * 그대로다. ROLE_CHANGE는 "PXROLE"의 ASCII 바이트를 big-endian 정수로 읽은 값이다.
 */
class AdvisoryLockKeysUnitTest {

    private static long ascii(String s) {
        long v = 0;
        for (byte b : s.getBytes(StandardCharsets.US_ASCII)) {
            v = (v << 8) | (b & 0xFF);
        }
        return v;
    }

    private static List<Long> allKeys() throws IllegalAccessException {
        List<Long> keys = new ArrayList<>();
        for (Field f : AdvisoryLockKeys.class.getDeclaredFields()) {
            int m = f.getModifiers();
            if (Modifier.isStatic(m) && Modifier.isFinal(m) && f.getType() == long.class) {
                keys.add(f.getLong(null));
            }
        }
        return keys;
    }

    @Test
    void allKeysAreDistinctAndRegisteredHere() throws Exception {
        List<Long> keys = allKeys();
        assertThat(keys).hasSize(2);   // X7 시점: OUTBOX_CLAIM, ROLE_CHANGE (NOTICE_PIN은 X8)
        Set<Long> unique = new HashSet<>(keys);
        assertThat(unique).hasSameSizeAs(keys);
    }

    @Test
    void outboxClaimKeyKeepsP5ValueAndOutboxUsesTheCentralConstant() {
        assertThat(AdvisoryLockKeys.OUTBOX_CLAIM).isEqualTo(0x50_35_52_45_4C_41_59L).isEqualTo(22576625603068249L)
                .isEqualTo(ascii("P5RELAY"));
        assertThat(OutboxRepository.CLAIM_LOCK_KEY).isEqualTo(AdvisoryLockKeys.OUTBOX_CLAIM);
    }

    @Test
    void roleChangeKeyIsPxroleAsciiAndDiffersFromOutbox() {
        assertThat(AdvisoryLockKeys.ROLE_CHANGE).isEqualTo(0x50_58_52_4F_4C_45L).isEqualTo(88340268272709L)
                .isEqualTo(ascii("PXROLE"));
        assertThat(AdvisoryLockKeys.ROLE_CHANGE).isNotEqualTo(AdvisoryLockKeys.OUTBOX_CLAIM)
                .isNotEqualTo(OutboxRepository.CLAIM_LOCK_KEY);
    }
}

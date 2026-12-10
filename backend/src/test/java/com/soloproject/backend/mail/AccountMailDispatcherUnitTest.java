package com.soloproject.backend.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailSendException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * PX X2 커밋 후 메일 발송과 실패 계약 (SPEC §10.2 Q1, AGENTS §9.5 토큰·메일). DB·Spring 컨텍스트·SMTP 없음.
 * 트랜잭션은 동기화 관리자로 흉내 내고, 커밋·롤백은 등록된 동기화의 콜백을 직접 부른다. 대기는 latch로 제어한다.
 */
class AccountMailDispatcherUnitTest {

    private static final String SECRET_RECIPIENT = "secret.person@example.com";
    private static final String SECRET_LINK = "http://localhost:5173/password-reset#token=RAWTOKEN-should-not-leak";

    /** 테스트용 발송기: 동작을 바꿀 수 있고, 보낸 메일과 스레드를 기록한다 */
    static final class RecordingSender implements AccountMailSender {
        final List<AccountMail> sent = new CopyOnWriteArrayList<>();
        final List<String> threads = new CopyOnWriteArrayList<>();
        volatile Consumer<AccountMail> behavior = m -> { };
        volatile CountDownLatch done = new CountDownLatch(1);

        @Override
        public void send(AccountMail mail) {
            threads.add(Thread.currentThread().getName());
            try {
                behavior.accept(mail);
                sent.add(mail);
            } finally {
                done.countDown();
            }
        }
    }

    private RecordingSender sender;
    private AccountMailDispatcher dispatcher;
    private ListAppender<ILoggingEvent> logs;
    private Logger logger;

    @BeforeEach
    void setUp() {
        sender = new RecordingSender();
        dispatcher = new AccountMailDispatcher(sender);
        logger = (Logger) LoggerFactory.getLogger(AccountMailDispatcher.class);
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        logger.detachAppender(logs);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
        dispatcher.destroy();
    }

    private static AccountMail mail(Long tokenId) {
        return new AccountMail(SECRET_RECIPIENT, "제목", "본문 " + SECRET_LINK, "PASSWORD_RESET", tokenId);
    }

    private static void beginTransaction() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
    }

    private static List<TransactionSynchronization> endTransaction() {
        List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(false);
        return syncs;
    }

    private static void commit(List<TransactionSynchronization> syncs) {
        syncs.forEach(TransactionSynchronization::afterCommit);
        syncs.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
    }

    private void assertLogsHoldOnlyAllowedValues() {
        for (ILoggingEvent e : logs.list) {
            String text = e.getFormattedMessage();
            assertThat(text).doesNotContain(SECRET_RECIPIENT, "RAWTOKEN", "#token=", "본문", "제목", "smtp-detail");
            assertThat(e.getThrowableProxy()).as("스택 트레이스 없음").isNull();
        }
    }

    @Test
    void outsideATransactionRegistrationIsRefusedAndNothingIsSent() {
        assertThatThrownBy(() -> dispatcher.sendAfterCommit(mail(1L))).isInstanceOf(IllegalStateException.class);
        // 동기화만 있고 실제 트랜잭션이 없어도 거부
        TransactionSynchronizationManager.initSynchronization();
        assertThatThrownBy(() -> dispatcher.sendAfterCommit(mail(1L))).isInstanceOf(IllegalStateException.class);
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void mailIsSentOnlyAfterCommitOnTheDedicatedWorker() throws Exception {
        beginTransaction();
        dispatcher.sendAfterCommit(mail(11L));
        assertThat(sender.sent).as("커밋 전에는 보내지 않는다").isEmpty();
        List<TransactionSynchronization> syncs = endTransaction();
        assertThat(sender.done.await(100, TimeUnit.MILLISECONDS)).isFalse();

        commit(syncs);

        assertThat(sender.done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(sender.sent).hasSize(1);
        assertThat(sender.threads).allMatch(t -> t.startsWith("account-mail-"));
        assertThat(logs.list).isEmpty();
    }

    @Test
    void rollbackNeverSends() throws Exception {
        beginTransaction();
        dispatcher.sendAfterCommit(mail(12L));
        List<TransactionSynchronization> syncs = endTransaction();
        syncs.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        assertThat(sender.done.await(300, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(sender.sent).isEmpty();
    }

    @Test
    void smtpFailureIsLoggedWithStagePurposeTokenIdAndClassNameOnly() throws Exception {
        sender.behavior = m -> {
            throw new MailSendException("smtp-detail failed for " + SECRET_RECIPIENT + " " + SECRET_LINK);
        };
        beginTransaction();
        dispatcher.sendAfterCommit(mail(13L));
        commit(endTransaction());   // 커밋 자체는 예외 없이 끝난다

        assertThat(sender.done.await(5, TimeUnit.SECONDS)).isTrue();
        awaitLogs(1);
        assertThat(logs.list).singleElement().satisfies(e -> {
            assertThat(e.getLevel().toString()).isEqualTo("WARN");
            assertThat(e.getFormattedMessage()).isEqualTo("account mail failed stage=SEND purpose=PASSWORD_RESET "
                    + "tokenId=13 type=org.springframework.mail.MailSendException");
        });
        assertLogsHoldOnlyAllowedValues();
        assertThat(sender.sent).isEmpty();   // 재시도·자동 재발송 없음
    }

    @Test
    void fullQueueRejectsTheNextMailWithoutThrowingOrSendingOnTheCallerThread() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch firstStarted = new CountDownLatch(1);
        sender.behavior = m -> {
            firstStarted.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        sender.done = new CountDownLatch(AccountMailDispatcher.QUEUE_CAPACITY + 1);

        // 작업자 1개가 첫 메일에서 멈춘 상태에서 큐 100개를 채운다
        dispatcher.enqueue(mail(1L));
        assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < AccountMailDispatcher.QUEUE_CAPACITY; i++) {
            dispatcher.enqueue(mail(100L + i));
        }
        assertThat(dispatcher.queuedCount()).isEqualTo(AccountMailDispatcher.QUEUE_CAPACITY);

        // 102번째: 큐 포화 → 거절. 호출자에게 예외가 나가지 않고 호출자 스레드에서 보내지 않는다
        String caller = Thread.currentThread().getName();
        beginTransaction();
        dispatcher.sendAfterCommit(mail(999L));
        commit(endTransaction());

        assertThat(logs.list).singleElement().extracting(ILoggingEvent::getFormattedMessage)
                .isEqualTo("account mail failed stage=ENQUEUE purpose=PASSWORD_RESET tokenId=999 "
                        + "type=java.util.concurrent.RejectedExecutionException");
        release.countDown();
        assertThat(sender.done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(sender.sent).hasSize(AccountMailDispatcher.QUEUE_CAPACITY + 1)
                .noneMatch(m -> Long.valueOf(999L).equals(m.tokenId()));
        assertThat(sender.threads).doesNotContain(caller);
        assertLogsHoldOnlyAllowedValues();
    }

    @Test
    void anErrorIsNotSwallowedButTheWorkerIsReplacedAndLaterMailStillGoesOut() throws Exception {
        sender.behavior = m -> {
            throw new AssertionError("jvm-level failure " + SECRET_RECIPIENT);
        };
        dispatcher.enqueue(mail(21L));
        assertThat(sender.done.await(5, TimeUnit.SECONDS)).isTrue();
        awaitLogs(1);
        assertThat(logs.list).singleElement().extracting(ILoggingEvent::getFormattedMessage)
                .isEqualTo("account mail failed stage=SEND purpose=UNKNOWN tokenId=null type=java.lang.AssertionError");

        sender.behavior = m -> { };
        sender.done = new CountDownLatch(1);
        dispatcher.enqueue(mail(22L));
        assertThat(sender.done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(sender.sent).extracting(AccountMail::tokenId).containsExactly(22L);
        assertLogsHoldOnlyAllowedValues();
    }

    @Test
    void successNoticeMailWithoutTokenIdLogsNullTokenId() throws Exception {
        sender.behavior = m -> {
            throw new MailSendException("x");
        };
        dispatcher.enqueue(new AccountMail(SECRET_RECIPIENT, "안내", "재설정 완료", "RESET_SUCCESS_NOTICE", null));
        assertThat(sender.done.await(5, TimeUnit.SECONDS)).isTrue();
        awaitLogs(1);
        assertThat(logs.list.getFirst().getFormattedMessage())
                .isEqualTo("account mail failed stage=SEND purpose=RESET_SUCCESS_NOTICE tokenId=null "
                        + "type=org.springframework.mail.MailSendException");
    }

    @Test
    void executorIsOneWorkerWithABoundedQueueOf100AndAbortPolicy() {
        var executor = AccountMailDispatcher.newExecutor();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(1);
            assertThat(executor.getMaximumPoolSize()).isEqualTo(1);
            assertThat(executor.getQueue().remainingCapacity()).isEqualTo(100);
            assertThat(executor.getRejectedExecutionHandler())
                    .isInstanceOf(java.util.concurrent.ThreadPoolExecutor.AbortPolicy.class);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void mailToStringHidesRecipientSubjectAndBody() {
        AccountMail m = mail(5L);
        assertThat(m.toString()).doesNotContain(SECRET_RECIPIENT, SECRET_LINK, "제목", "RAWTOKEN")
                .contains("logPurpose=PASSWORD_RESET", "tokenId=5");
    }

    private void awaitLogs(int n) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (logs.list.size() < n && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }
}

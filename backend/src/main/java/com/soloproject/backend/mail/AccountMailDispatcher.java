package com.soloproject.backend.mail;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 계정 메일을 <b>커밋 후에</b> 메일 전용 실행기로 보낸다 (PX X2, SPEC §10.2 발송 구조·Q1 실패 계약, AGENTS §2·§5).
 * <ul>
 *   <li>{@link #sendAfterCommit}: 활성 트랜잭션에 {@code afterCommit} 동기화를 등록한다. 커밋 전에는 보내지 않고, 롤백되면 보내지 않는다.
 *       트랜잭션 밖에서 부르면 설계 오류로 즉시 알린다.</li>
 *   <li>실행기: 작업자 1, 대기 큐 100, 포화 시 거절(AbortPolicy). 호출자 스레드에서 직접 보내지 않는다. SMTP 호출은 이 작업자에서만
 *       (트랜잭션 밖) 실행된다. 앱 전체 Executor 빈으로 등록하지 않는다(기본 applicationTaskExecutor 구성을 바꾸지 않음).</li>
 *   <li>큐 등록 실패(포화·종료)와 발송 실패는 잡아서 WARN 로그만 남기고, 이미 커밋된 결과와 응답을 바꾸지 않는다. 재시도·자동 재발송·
 *       영속 큐 없음. 토큰은 만료·소비·폐기 전까지 그대로 유효하다. 서버 종료 때 큐에 남은 메일은 사라진다(메모리 큐 한계).</li>
 *   <li>WARN 로그는 단계({@code ENQUEUE}·{@code SEND})·목적·토큰 id·예외 클래스 이름만. 예외 메시지·스택 트레이스·원인 사슬 메시지·
 *       수신 주소·본문·링크·토큰은 어떤 수준으로도 남기지 않는다. {@link Error}는 삼키지 않는다(작업자 스레드의 처리되지 않은 예외
 *       처리기가 같은 형식으로 기록하고, 풀이 작업자를 다시 만든다).</li>
 * </ul>
 */
@Component
public class AccountMailDispatcher implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(AccountMailDispatcher.class);

    public static final int WORKERS = 1;
    public static final int QUEUE_CAPACITY = 100;
    static final String STAGE_ENQUEUE = "ENQUEUE";
    static final String STAGE_SEND = "SEND";
    private static final long SHUTDOWN_WAIT_SECONDS = 5;

    private final AccountMailSender sender;
    private final ThreadPoolExecutor executor;

    @Autowired   // 생성자가 둘이라 운영용을 명시한다(두 번째는 테스트용 실행기 주입)
    public AccountMailDispatcher(AccountMailSender sender) {
        this(sender, newExecutor());
    }

    AccountMailDispatcher(AccountMailSender sender, ThreadPoolExecutor executor) {
        this.sender = sender;
        this.executor = executor;
    }

    static ThreadPoolExecutor newExecutor() {
        return new ThreadPoolExecutor(WORKERS, WORKERS, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY), threadFactory(), new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadFactory threadFactory() {
        AtomicInteger seq = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, "account-mail-" + seq.incrementAndGet());
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((thread, e) ->
                    log.warn("account mail failed stage={} purpose={} tokenId={} type={}", STAGE_SEND, "UNKNOWN", null,
                            e.getClass().getName()));
            return t;
        };
    }

    /**
     * 현재 트랜잭션이 커밋된 뒤 {@code mail}을 큐에 넣는다. 등록만 하고 바로 돌아온다.
     *
     * @throws IllegalStateException 실제 트랜잭션·동기화가 없을 때(커밋 후 발송을 보장할 수 없으므로)
     */
    public void sendAfterCommit(AccountMail mail) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("account mail must be registered inside a transaction (sent after commit)");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                enqueue(mail);
            }
        });
    }

    /** 커밋 후 호출: 큐 등록. 실패해도 예외를 밖으로 내보내지 않는다(이미 커밋된 업무·응답 계약 유지) */
    void enqueue(AccountMail mail) {
        try {
            executor.execute(() -> deliver(mail));
        } catch (RuntimeException e) {   // RejectedExecutionException(큐 100 포화·종료) 포함
            warn(STAGE_ENQUEUE, mail, e);
        }
    }

    private void deliver(AccountMail mail) {
        try {
            sender.send(mail);
        } catch (RuntimeException e) {
            warn(STAGE_SEND, mail, e);
        }
    }

    /** 허용된 값만: 단계·목적·토큰 id·예외 클래스 이름. 예외 객체 자체를 넘기지 않는다(스택 트레이스·메시지 출력 방지) */
    private static void warn(String stage, AccountMail mail, RuntimeException e) {
        log.warn("account mail failed stage={} purpose={} tokenId={} type={}", stage, mail.logPurpose(), mail.tokenId(),
                e.getClass().getName());
    }

    /** 테스트용: 대기 중인 메일 수 */
    int queuedCount() {
        return executor.getQueue().size();
    }

    @Override
    public void destroy() throws InterruptedException {
        executor.shutdown();
        if (!executor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
            executor.shutdownNow();   // 남은 메일은 사라진다(SPEC §10.2 Q1 "서버 종료" 줄)
        }
    }
}

package com.soloproject.backend.importbatch;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

/**
 * P5 최종 보완 B (2026-12-01 사용자 승인): 별도 프로세스 파일 잠금 검증용 <b>테스트 전용</b> 자식 JVM 진입점.
 * 실제 {@link ImportFileStorage#reserve()}·{@link ImportFileStorage.Reservation#write}·{@link ImportFileStorage.Reservation#close()}만
 * 부른다. DB·Spring·서버를 띄우지 않는다. 표준 입출력 한 줄 신호로 부모 테스트와 맞춘다(모든 신호 줄은 {@link #PREFIX}로 시작).
 * <ul>
 *   <li>시작: 예약 → 내용 쓰기 → {@code CHILD:RESERVED <name>}</li>
 *   <li>{@code RELEASE}: {@code CHILD:RELEASING} → close() → {@code CHILD:RELEASED} → 다음 줄(또는 입력 끝)에서 정상 종료</li>
 *   <li>{@code HALT} 또는 입력 끝(부모 종료): 정리 없이 즉시 종료 ({@link Runtime#halt}, 비정상 종료와 같다)</li>
 * </ul>
 */
public final class UploadLockChildProcess {

    static final String PREFIX = "CHILD:";

    private UploadLockChildProcess() {
    }

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        ImportFileStorage storage = new ImportFileStorage(new ImportProperties(Path.of(args[0]).toString(),
                Duration.ofMinutes(10), 3, 1000, new ImportProperties.Worker(false, Duration.ofSeconds(2))));
        ImportFileStorage.Reservation r = storage.reserve();
        r.write("date,description,amount\n2019-01-01,child,1\n".getBytes(StandardCharsets.UTF_8));
        out.println(PREFIX + "RESERVED " + r.name());
        String command = in.readLine();
        if ("RELEASE".equals(command)) {
            out.println(PREFIX + "RELEASING");
            r.close();
            out.println(PREFIX + "RELEASED");
            in.readLine();
            System.exit(0);
        }
        Runtime.getRuntime().halt(137);
    }
}

package com.soloproject.backend.importbatch;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.soloproject.backend.global.db.DeadlockRetry;
import com.soloproject.backend.global.error.ApiException;
import com.soloproject.backend.global.error.ErrorCode;
import com.soloproject.backend.ingestion.CsvText;
import com.soloproject.backend.ingestion.InvalidFileFormatException;
import com.soloproject.backend.ingestion.KaggleSampleCsvAdapter;
import com.soloproject.backend.ingestion.TransactionIngestionAdapter;

/**
 * 업로드 접수 순서 (SPEC §2.5 ①). <b>트랜잭션이 없다</b>: 파일 저장은 트랜잭션 밖에서, 접수 트랜잭션 전에 한다(AGENTS §4.1).
 * <ol>
 *   <li>입력 검증: sourceType, exchangeRate, 크기(10MB), 확장자(.csv), 인코딩·헤더·CSV 구조.</li>
 *   <li>파일 이름 예약({@link ImportFileStorage#reserve}) + 저장 + SHA-256. 예약은 아래 4까지 쥔다.</li>
 *   <li>접수 트랜잭션 ({@link ImportAcceptance}, 교착 상태면 {@link DeadlockRetry}로 1회 재시도).</li>
 *   <li>새 import를 만들지 않았거나(재전송, 같은 완료 파일) 접수가 실패하면 저장한 파일을 바로 지운다.</li>
 * </ol>
 */
@Service
public class ImportUploadService {

    public static final long MAX_FILE_BYTES = 10L * 1024 * 1024;
    /** NUMERIC(12, 4): 정수부 8자리, 소수 4자리 */
    private static final Pattern RATE = Pattern.compile("\\d{1,8}(\\.\\d{1,4})?");
    private static final int FILENAME_MAX = 255;

    private final ImportAdapters adapters;
    private final ImportFileStorage storage;
    private final ImportAcceptance acceptance;
    private final DeadlockRetry deadlockRetry;

    public ImportUploadService(ImportAdapters adapters, ImportFileStorage storage, ImportAcceptance acceptance,
                               DeadlockRetry deadlockRetry) {
        this.adapters = adapters;
        this.storage = storage;
        this.acceptance = acceptance;
        this.deadlockRetry = deadlockRetry;
    }

    public ImportAcceptance.Result upload(long userId, String idempotencyKey, MultipartFile file, String sourceType,
                                          String exchangeRate) {
        TransactionIngestionAdapter adapter = adapters.find(sourceType)
                .orElseThrow(() -> ApiException.invalidWithFieldMessage(ImportErrorMessages.SOURCE_TYPE, "sourceType", "must be KAGGLE_SAMPLE or DOMESTIC_CARD"));
        BigDecimal rate = parseRate(adapter.sourceType(), exchangeRate);
        if (file == null) {
            throw ApiException.invalidWithFieldMessage(ImportErrorMessages.FILE_REQUIRED, "file", "required part is missing");
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            throw new ApiException(ErrorCode.FILE_TOO_LARGE);
        }
        String filename = baseName(file.getOriginalFilename());
        boolean csvExtension = filename != null && filename.toLowerCase(Locale.ROOT).endsWith(".csv");
        if (!csvExtension || file.isEmpty()) {     // 검사 순서·조건은 그대로, 어느 쪽인지에 따라 문구만 다르다
            throw new ApiException(ErrorCode.INVALID_FILE_FORMAT,
                    csvExtension ? ImportErrorMessages.EMPTY_FILE : ImportErrorMessages.EXTENSION);
        }
        if (CsvText.length(filename) > FILENAME_MAX) {
            throw ApiException.invalidWithFieldMessage(ImportErrorMessages.FILENAME_TOO_LONG, "file", "file name must be at most 255 characters");
        }
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            adapter.parse(content);   // 인코딩·헤더·CSV 구조 확인 (행 단위 문제는 적재 때 기록)
        } catch (InvalidFileFormatException e) {
            String message = ImportErrorMessages.forFileFormat(e.getMessage());
            throw message == null ? new ApiException(ErrorCode.INVALID_FILE_FORMAT)
                    : new ApiException(ErrorCode.INVALID_FILE_FORMAT, message);
        }

        String sha256 = ImportAcceptance.sha256Hex(content);
        // 트랜잭션 밖. 파일을 만들기 전에 이름을 예약하고, 접수가 끝나고 자기 정리까지 마칠 때까지 쥔다 (정리 배치 보호, 5-8 보완 A)
        try (ImportFileStorage.Reservation reservation = storage.reserve()) {
            String filePath = reservation.name();
            ImportAcceptance.Result result;
            try {
                reservation.write(content);
                result = deadlockRetry.run("import.accept", () -> acceptance.accept(userId, idempotencyKey,
                        adapter.sourceType(), rate, filename, sha256, filePath));
            } catch (DataIntegrityViolationException e) {
                storage.deleteQuietly(filePath);
                if (isInProgressViolation(e)) {
                    throw new ApiException(ErrorCode.IMPORT_IN_PROGRESS);                       // AGENTS §4.3
                }
                throw e;
            } catch (RuntimeException e) {
                storage.deleteQuietly(filePath);
                throw e;
            }
            if (!result.created()) {
                storage.deleteQuietly(filePath);    // 재전송·같은 완료 파일: 새 import가 이 파일을 가리키지 않는다
            }
            return result;
        }
    }

    /** KAGGLE_SAMPLE은 필수(요청 값을 그대로 쓰고 기본값을 넣지 않는다), DOMESTIC_CARD는 보내면 400 */
    private static BigDecimal parseRate(String sourceType, String exchangeRate) {
        boolean given = exchangeRate != null && !exchangeRate.isBlank();
        if (!KaggleSampleCsvAdapter.SOURCE_TYPE.equals(sourceType)) {
            if (given) {
                throw ApiException.invalidWithFieldMessage(ImportErrorMessages.RATE_NOT_ALLOWED, "exchangeRate", "must be empty for KRW files");
            }
            return null;
        }
        if (!given) {
            throw ApiException.invalidWithFieldMessage(ImportErrorMessages.RATE_REQUIRED, "exchangeRate", "required for KAGGLE_SAMPLE");
        }
        String v = exchangeRate.strip();
        if (!RATE.matcher(v).matches() || new BigDecimal(v).signum() <= 0) {
            throw ApiException.invalidWithFieldMessage(ImportErrorMessages.RATE_INVALID, "exchangeRate",
                    "must be a positive decimal with up to 8 integer and 4 fraction digits");
        }
        return new BigDecimal(v);
    }

    /** 브라우저가 경로를 함께 보내도 파일 이름만 쓴다 */
    private static String baseName(String original) {
        if (original == null) {
            return null;
        }
        String name = original.substring(Math.max(original.lastIndexOf('/'), original.lastIndexOf('\\')) + 1).strip();
        return name.isEmpty() ? null : name;
    }

    private static boolean isInProgressViolation(DataIntegrityViolationException e) {
        Throwable t = e;
        while (t != null) {
            if (t.getMessage() != null && t.getMessage().contains("uq_import_in_progress")) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }
}

package com.soloproject.backend.ingestion;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

/**
 * CSV 공통 처리: 인코딩 판별과 레코드 분리 (SPEC §2.1 D2, §2.5 ⑤).
 * <ul>
 *   <li>인코딩: BOM이 있으면 UTF-8 → 엄격한 UTF-8 디코딩 성공 시 UTF-8 → 엄격한 CP949 성공 시 CP949 → 모두 실패하면 형식 오류.</li>
 *   <li>CSV 구조는 RFC 4180(쉼표, 큰따옴표, 따옴표 안 줄바꿈 허용). 빈 줄은 레코드가 아니다.</li>
 *   <li>행 번호: 헤더를 뺀 레코드 순번(1부터). 따옴표 안 줄바꿈이 있으면 텍스트 줄 번호와 다를 수 있다.</li>
 * </ul>
 */
public final class CsvText {

    /** CP949(MS949). JDK 표준 확장 문자셋 */
    static final Charset CP949 = Charset.forName("x-windows-949");

    private static final CSVFormat FORMAT = CSVFormat.RFC4180.builder().setIgnoreEmptyLines(true).get();

    /** 헤더 다음 데이터 레코드. values는 앞뒤 공백을 지운 값 */
    public record Row(int rowNumber, List<String> values) {
    }

    /** 파싱된 파일: 헤더와 데이터 레코드 */
    public record Parsed(List<String> header, List<Row> rows) {
    }

    private CsvText() {
    }

    /** 바이트를 문자열로 디코딩한다. 판별 순서는 클래스 설명 참고 */
    public static String decode(byte[] content) {
        if (content.length >= 3 && (content[0] & 0xFF) == 0xEF && (content[1] & 0xFF) == 0xBB
                && (content[2] & 0xFF) == 0xBF) {
            return strict(StandardCharsets.UTF_8, content, 3)
                    .orElseThrow(() -> new InvalidFileFormatException("INVALID_ENCODING"));
        }
        return strict(StandardCharsets.UTF_8, content, 0)
                .or(() -> strict(CP949, content, 0))
                .orElseThrow(() -> new InvalidFileFormatException("INVALID_ENCODING"));
    }

    private static java.util.Optional<String> strict(Charset charset, byte[] content, int offset) {
        try {
            return java.util.Optional.of(charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content, offset, content.length - offset))
                    .toString());
        } catch (CharacterCodingException e) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 디코딩·레코드 분리 후 헤더가 expectedHeader와 정확히 같은지 확인한다(순서·이름, 앞뒤 공백 무시).
     * 헤더가 없거나 다르면, 또는 따옴표가 닫히지 않는 등 CSV 구조가 잘못됐으면 {@link InvalidFileFormatException}.
     */
    public static Parsed parse(byte[] content, List<String> expectedHeader) {
        String text = decode(content);
        List<String> header = null;
        List<Row> rows = new ArrayList<>();
        try (CSVParser parser = FORMAT.parse(new StringReader(text))) {
            for (CSVRecord record : parser) {
                List<String> values = new ArrayList<>(record.size());
                record.forEach(v -> values.add(v == null ? "" : v.strip()));
                if (header == null) {
                    header = values;
                    if (!header.equals(expectedHeader)) {
                        throw new InvalidFileFormatException("HEADER_MISMATCH");
                    }
                } else {
                    rows.add(new Row(Math.toIntExact(record.getRecordNumber() - 1), List.copyOf(values)));
                }
            }
        } catch (UncheckedIOException | IOException e) {
            throw new InvalidFileFormatException("MALFORMED_CSV");
        }
        if (header == null) {
            throw new InvalidFileFormatException("HEADER_MISSING");
        }
        return new Parsed(List.copyOf(header), List.copyOf(rows));
    }

    /** PostgreSQL VARCHAR(n)과 같은 기준(문자 수 = 코드 포인트 수) */
    public static int length(String value) {
        return value.codePointCount(0, value.length());
    }
}

package com.soloproject.backend.importbatch;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 업로드 파일 저장소 (SPEC §2.5 ①-2). DB 트랜잭션 밖에서 쓴다.
 * <ul>
 *   <li>파일 이름은 {@code {UUID}.csv}로 서버가 정한다. 사용자의 원본 파일명은 경로에 쓰지 않는다(경로 조작 방지).</li>
 *   <li>DB에는 저장 폴더 기준 파일 이름만 기록한다. 이름이 저장 폴더 밖을 가리키면 거부한다.</li>
 *   <li>저장 폴더는 Git 제외 대상이다({@code .gitignore}의 {@code storage/}, 테스트는 {@code build/}).</li>
 * </ul>
 */
@Component
public class ImportFileStorage {

    private static final Logger log = LoggerFactory.getLogger(ImportFileStorage.class);

    /** 저장된 파일 (정리 배치용) */
    public record StoredFile(String name, Instant lastModified) {
    }

    private final Path root;

    public ImportFileStorage(ImportProperties properties) {
        this.root = Path.of(properties.storageDir()).toAbsolutePath().normalize();
    }

    /** 새 파일로 저장하고 file_path 값(파일 이름)을 돌려준다 */
    public String write(byte[] content) {
        String name = UUID.randomUUID() + ".csv";
        try {
            Files.createDirectories(root);
            Files.write(resolve(name), content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to store upload", e);
        }
        return name;
    }

    public byte[] read(String name) throws IOException {
        return Files.readAllBytes(resolve(name));
    }

    public boolean exists(String name) {
        return Files.exists(resolve(name));
    }

    /** 없으면 아무 일도 하지 않는다. 실패는 기록만 한다(정리 배치가 다시 지운다). */
    public boolean deleteQuietly(String name) {
        try {
            return Files.deleteIfExists(resolve(name));
        } catch (IOException | RuntimeException e) {
            log.warn("failed to delete stored upload name={} type={}", name, e.getClass().getSimpleName());
            return false;
        }
    }

    public List<StoredFile> list() {
        List<StoredFile> files = new ArrayList<>();
        if (!Files.isDirectory(root)) {
            return files;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root, "*.csv")) {
            for (Path p : stream) {
                files.add(new StoredFile(p.getFileName().toString(), Files.getLastModifiedTime(p).toInstant()));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return files;
    }

    /** 테스트·정리 배치용: 실제 경로 */
    Path resolve(String name) {
        Path p = root.resolve(name).normalize();
        if (!p.getParent().equals(root)) {
            throw new IllegalArgumentException("path outside storage");
        }
        return p;
    }
}

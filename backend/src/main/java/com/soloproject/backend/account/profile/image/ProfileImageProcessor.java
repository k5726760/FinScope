package com.soloproject.backend.account.profile.image;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

import org.springframework.stereotype.Component;

/**
 * 프로필 사진 검증·재인코딩 (PY Y2, SPEC §11.3, 설계 §5.5). JDK ImageIO만 쓰고(새 라이브러리 없음), 파일·DB·HTTP와 무관한 순수 처리다.
 * <ol>
 *   <li>빈 파일 → {@link Reason#EMPTY}, 2MB(2,097,152바이트) 초과 → {@link Reason#TOO_LARGE} (정확히 2MB는 허용)</li>
 *   <li>확장자·{@code Content-Type}은 보지 않는다. 실제 시그니처로 판정: JPEG {@code FF D8 FF}, PNG 8바이트
 *       {@code 89 50 4E 47 0D 0A 1A 0A}. 그 밖(GIF·SVG·위장 파일 포함) → {@link Reason#UNSUPPORTED_FORMAT}</li>
 *   <li>시그니처에 맞는 JDK 디코더({@code com.sun.imageio.plugins.*})로 <b>헤더의 해상도만</b> 먼저 읽는다(전체 디코딩 전). 가로·세로가 각각
 *       64~4096px 밖이면 {@link Reason#BAD_DIMENSIONS}. 작은 파일이 큰 해상도를 선언해도 디코딩하지 않고 거부한다</li>
 *   <li>중앙 정사각형만 디코딩한다(필요하면 축소 표본 추출로 메모리를 줄인다). 헤더를 읽지 못하거나, 디코딩이 실패하거나, 디코더가 경고
 *       (예: JPEG 데이터가 중간에 끊김)를 내면 → {@link Reason#UNREADABLE}</li>
 *   <li>흰 배경 RGB에 합성(투명 PNG의 투명 부분은 흰색)하고 256×256으로 줄이거나 늘린 뒤 메타데이터 없이 JPEG로 다시 만든다(EXIF·ICC·주석 없음,
 *       JFIF 기본 머리만). EXIF 방향 값은 읽지 않으므로 적용하지 않는다(메타데이터를 무시하고 지운다)</li>
 * </ol>
 * JPEG 품질 0.85: 256×256 아바타에서 JDK 기본값(0.75)보다 경계·피부 톤의 블록 왜곡이 덜 보이고, 결과 크기는 수십 KB 수준이다(명세에 값이 없어
 * Y2에서 정한 구현 값).
 */
@Component
public class ProfileImageProcessor {

    /** 사진 파일 최대 크기 2MB (정확히 2MB 허용) */
    public static final long MAX_BYTES = 2L * 1024 * 1024;
    public static final int MIN_PIXELS = 64;
    public static final int MAX_PIXELS = 4096;
    public static final int OUTPUT_PIXELS = 256;
    public static final float JPEG_QUALITY = 0.85f;

    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

    public enum Format { JPEG, PNG }

    /** 거부 사유 (컨트롤러가 400·413 문구로 바꾼다) */
    public enum Reason { EMPTY, TOO_LARGE, UNSUPPORTED_FORMAT, BAD_DIMENSIONS, UNREADABLE }

    /** 거부. 메시지에 입력 내용을 담지 않는다 */
    public static final class Rejected extends Exception {
        private static final long serialVersionUID = 1L;
        private final Reason reason;

        public Rejected(Reason reason) {
            super(reason.name(), null, false, false);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /** 검증과 재인코딩. 성공하면 256×256 JPEG 바이트 */
    public byte[] process(byte[] input) throws Rejected {
        if (input == null || input.length == 0) {
            throw new Rejected(Reason.EMPTY);
        }
        if (input.length > MAX_BYTES) {
            throw new Rejected(Reason.TOO_LARGE);
        }
        Format format = detect(input);
        if (format == null) {
            throw new Rejected(Reason.UNSUPPORTED_FORMAT);
        }
        BufferedImage square = decodeCenterSquare(input, format);
        return encodeJpeg(resize(onWhite(square)));
    }

    /** 실제 시그니처 판정. JPEG·PNG가 아니면 null */
    public static Format detect(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return Format.JPEG;
        }
        if (b.length >= PNG_SIGNATURE.length) {
            for (int i = 0; i < PNG_SIGNATURE.length; i++) {
                if (b[i] != PNG_SIGNATURE[i]) {
                    return null;
                }
            }
            return Format.PNG;
        }
        return null;
    }

    private static BufferedImage decodeCenterSquare(byte[] input, Format format) throws Rejected {
        ImageReader reader = jdkReader(format);
        AtomicBoolean warned = new AtomicBoolean();
        reader.addIIOReadWarningListener((source, warning) -> warned.set(true));
        try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(input))) {
            reader.setInput(in, true, true);   // 앞으로만 읽기, 메타데이터 무시
            int width;
            int height;
            try {
                width = reader.getWidth(0);    // 헤더만 읽는다 (전체 디코딩 전)
                height = reader.getHeight(0);
            } catch (IOException | RuntimeException e) {
                throw new Rejected(Reason.UNREADABLE);
            }
            if (width < MIN_PIXELS || width > MAX_PIXELS || height < MIN_PIXELS || height > MAX_PIXELS) {
                throw new Rejected(Reason.BAD_DIMENSIONS);
            }
            int side = Math.min(width, height);
            ImageReadParam param = reader.getDefaultReadParam();
            param.setSourceRegion(new Rectangle((width - side) / 2, (height - side) / 2, side, side));
            int step = Math.max(1, side / (OUTPUT_PIXELS * 2));   // 출력의 2배 이상 해상도만 남기고 줄여 읽는다
            param.setSourceSubsampling(step, step, 0, 0);
            BufferedImage image;
            try {
                image = reader.read(0, param);
            } catch (IOException | RuntimeException e) {
                throw new Rejected(Reason.UNREADABLE);
            }
            if (image == null || warned.get()) {
                throw new Rejected(Reason.UNREADABLE);
            }
            return image;
        } catch (IOException e) {
            throw new Rejected(Reason.UNREADABLE);
        } finally {
            reader.dispose();
        }
    }

    /** JDK 내장 디코더만 쓴다(클래스패스의 다른 ImageIO 플러그인을 고르지 않는다) */
    private static ImageReader jdkReader(Format format) {
        String name = format == Format.JPEG ? "jpeg" : "png";
        String pkg = format == Format.JPEG ? "com.sun.imageio.plugins.jpeg." : "com.sun.imageio.plugins.png.";
        Iterator<ImageReader> it = ImageIO.getImageReadersByFormatName(name);
        while (it.hasNext()) {
            ImageReader r = it.next();
            if (r.getClass().getName().startsWith(pkg)) {
                return r;
            }
            r.dispose();
        }
        throw new IllegalStateException("JDK " + name + " reader not available");
    }

    private static ImageWriter jdkJpegWriter() {
        Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("jpeg");
        while (it.hasNext()) {
            ImageWriter w = it.next();
            if (w.getClass().getName().startsWith("com.sun.imageio.plugins.jpeg.")) {
                return w;
            }
            w.dispose();
        }
        throw new IllegalStateException("JDK jpeg writer not available");
    }

    /** 흰 배경 RGB로 합성 (투명 부분은 흰색) */
    private static BufferedImage onWhite(BufferedImage src) {
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, out.getWidth(), out.getHeight());
            g.drawImage(src, 0, 0, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    /** 2배 이상 크면 절반씩 줄인 뒤 마지막에 256×256 (큰 비율을 한 번에 줄일 때의 계단 현상 완화). 작으면 늘린다 */
    private static BufferedImage resize(BufferedImage src) {
        BufferedImage cur = src;
        while (cur.getWidth() >= OUTPUT_PIXELS * 2 && cur.getHeight() >= OUTPUT_PIXELS * 2) {
            cur = scale(cur, cur.getWidth() / 2, cur.getHeight() / 2);
        }
        return scale(cur, OUTPUT_PIXELS, OUTPUT_PIXELS);
    }

    private static BufferedImage scale(BufferedImage src, int w, int h) {
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.drawImage(src, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    /** 메타데이터 없이(null) JPEG로 쓴다: JFIF 기본 머리만 생기고 EXIF·ICC·주석은 없다 */
    private static byte[] encodeJpeg(BufferedImage image) {
        ImageWriter writer = jdkJpegWriter();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(32 * 1024);
        try (ImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(out);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(JPEG_QUALITY);
            writer.write(null, new IIOImage(image, null, null), param);
        } catch (IOException e) {
            throw new IllegalStateException("jpeg encoding failed", e);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }
}

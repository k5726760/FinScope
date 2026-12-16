package com.soloproject.backend.support;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;

/**
 * 테스트 소스 전용 합성 이미지 (PY Y2). 실제 사진·외부 파일을 쓰지 않고 실행마다 메모리에서 만든다(AGENTS §5 PY Y0 테스트 규칙).
 */
public final class ProfileImageFixtures {

    private ProfileImageFixtures() {
    }

    public static BufferedImage solid(int w, int h, Color color, int type) {
        BufferedImage img = new BufferedImage(w, h, type);
        Graphics2D g = img.createGraphics();
        try {
            g.setComposite(java.awt.AlphaComposite.Src);
            g.setColor(color);
            g.fillRect(0, 0, w, h);
        } finally {
            g.dispose();
        }
        return img;
    }

    public static byte[] encode(BufferedImage img, String format) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(img, format, out)) {
                throw new IllegalStateException("no writer for " + format);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    public static byte[] png(int w, int h, Color color) {
        return encode(solid(w, h, color, BufferedImage.TYPE_INT_RGB), "png");
    }

    public static byte[] jpeg(int w, int h, Color color) {
        return encode(solid(w, h, color, BufferedImage.TYPE_INT_RGB), "jpeg");
    }

    /** 완전히 투명한 PNG */
    public static byte[] transparentPng(int w, int h) {
        return encode(solid(w, h, new Color(0, 0, 0, 0), BufferedImage.TYPE_INT_ARGB), "png");
    }

    /** 가로 3등분 빨강·초록·파랑 (중앙 크롭 확인용) */
    public static byte[] stripesPng(int thirdWidth, int h) {
        BufferedImage img = new BufferedImage(thirdWidth * 3, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(Color.RED);
            g.fillRect(0, 0, thirdWidth, h);
            g.setColor(Color.GREEN);
            g.fillRect(thirdWidth, 0, thirdWidth, h);
            g.setColor(Color.BLUE);
            g.fillRect(thirdWidth * 2, 0, thirdWidth, h);
        } finally {
            g.dispose();
        }
        return encode(img, "png");
    }

    public static BufferedImage decode(byte[] bytes) {
        try {
            return ImageIO.read(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** JPEG SOI 바로 뒤에 세그먼트(마커 + 본문)를 넣는다 (EXIF APP1·주석 COM 등) */
    public static byte[] withJpegSegment(byte[] jpeg, int marker, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        out.write(0xFF);
        out.write(marker);
        int len = payload.length + 2;
        out.write(len >> 8);
        out.write(len & 0xFF);
        out.writeBytes(payload);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    /** 가짜 EXIF APP1 본문 (위치 정보처럼 보이는 문자열 포함) */
    public static byte[] fakeExifPayload() {
        byte[] head = "Exif\0\0".getBytes(StandardCharsets.ISO_8859_1);
        byte[] tail = "GPS-37.5665N-126.9780E-secret".getBytes(StandardCharsets.ISO_8859_1);
        ByteBuffer b = ByteBuffer.allocate(head.length + tail.length);
        b.put(head).put(tail);
        return b.array();
    }

    /** SOF0(baseline) 머리의 높이·너비를 바꾼다 (작은 파일이 큰 해상도를 선언) */
    public static byte[] patchJpegSize(byte[] jpeg, int w, int h) {
        byte[] b = jpeg.clone();
        for (int i = 2; i + 9 < b.length; ) {
            if ((b[i] & 0xFF) != 0xFF) {
                throw new IllegalStateException("not a marker");
            }
            int marker = b[i + 1] & 0xFF;
            int len = ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
            if (marker == 0xC0 || marker == 0xC2) {
                b[i + 5] = (byte) (h >> 8);
                b[i + 6] = (byte) h;
                b[i + 7] = (byte) (w >> 8);
                b[i + 8] = (byte) w;
                return b;
            }
            i += 2 + len;
        }
        throw new IllegalStateException("SOF not found");
    }

    /** IHDR의 너비·높이를 바꾸고 CRC를 다시 계산한다 */
    public static byte[] patchPngSize(byte[] png, int w, int h) {
        byte[] b = png.clone();
        // 8바이트 시그니처 + 길이(4) + "IHDR"(4) = 16에서 너비 시작
        ByteBuffer.wrap(b, 16, 8).putInt(w).putInt(h);
        CRC32 crc = new CRC32();
        crc.update(b, 12, 4 + 13);
        ByteBuffer.wrap(b, 12 + 4 + 13, 4).putInt((int) crc.getValue());
        return b;
    }

    /** IEND 앞에 보조(ancillary) 청크를 넣어 전체 크기를 정확히 {@code totalSize}로 만든다 */
    public static byte[] padPngTo(byte[] png, int totalSize) {
        int dataLen = totalSize - png.length - 12;
        if (dataLen < 0) {
            throw new IllegalArgumentException("png already larger");
        }
        byte[] type = "pdDg".getBytes(StandardCharsets.US_ASCII);   // 소문자 시작 = 보조 청크(디코더가 건너뜀)
        byte[] data = new byte[dataLen];
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(data);
        int iend = png.length - 12;
        ByteBuffer out = ByteBuffer.allocate(totalSize);
        out.put(png, 0, iend);
        out.putInt(dataLen).put(type).put(data).putInt((int) crc.getValue());
        out.put(png, iend, 12);
        return out.array();
    }

    /** SOS 전까지의 JPEG 마커 목록 (0xD8 SOI 제외) */
    public static List<Integer> jpegMarkers(byte[] jpeg) {
        List<Integer> markers = new ArrayList<>();
        int i = 2;
        while (i + 3 < jpeg.length) {
            if ((jpeg[i] & 0xFF) != 0xFF) {
                throw new IllegalStateException("not a marker at " + i);
            }
            int marker = jpeg[i + 1] & 0xFF;
            markers.add(marker);
            if (marker == 0xDA) {
                break;
            }
            int len = ((jpeg[i + 2] & 0xFF) << 8) | (jpeg[i + 3] & 0xFF);
            i += 2 + len;
        }
        return markers;
    }

    public static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    public static final byte[] GIF = {'G', 'I', 'F', '8', '9', 'a', 1, 0, 1, 0, (byte) 0x80, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF,
            (byte) 0xFF, '!', (byte) 0xF9, 4, 1, 0, 0, 0, 0, ',', 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 'D', 1, 0, ';'};
    public static final byte[] SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"100\" height=\"100\"><rect width=\"100\" height=\"100\"/></svg>"
            .getBytes(StandardCharsets.UTF_8);
    /** 이름·형식만 사진처럼 보이는 텍스트 (위장 파일) */
    public static final byte[] DISGUISED_TEXT = "this is not an image, just text pretending to be photo.jpg".getBytes(StandardCharsets.UTF_8);
}

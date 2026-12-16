package com.soloproject.backend.account.profile.image;

import static com.soloproject.backend.support.ProfileImageFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soloproject.backend.account.profile.image.ProfileImageProcessor.Reason;
import com.soloproject.backend.account.profile.image.ProfileImageProcessor.Rejected;

/**
 * 단위 테스트 (PY Y2, SPEC §11.3, 설계 §5.5·§10.2): 사진 검증·재인코딩. 합성 이미지만 쓴다(파일·DB·HTTP 없음).
 */
class ProfileImageProcessorY2UnitTest {

    private final ProfileImageProcessor processor = new ProfileImageProcessor();

    private Reason rejected(byte[] input) {
        try {
            processor.process(input);
        } catch (Rejected e) {
            return e.reason();
        }
        throw new AssertionError("expected rejection");
    }

    private static int[] rgb(BufferedImage img, int x, int y) {
        int p = img.getRGB(x, y);
        return new int[] {(p >> 16) & 0xFF, (p >> 8) & 0xFF, p & 0xFF};
    }

    // ------------------------------------------------------------------ 크기

    @Test
    void emptyOrMissingInputIsEmpty() {
        assertThat(rejected(new byte[0])).isEqualTo(Reason.EMPTY);
        assertThat(rejected(null)).isEqualTo(Reason.EMPTY);
    }

    @Test
    void exactlyTwoMegabytesIsAcceptedAndOneByteMoreIsTooLarge() throws Rejected {
        byte[] exact = padPngTo(png(128, 128, Color.ORANGE), (int) ProfileImageProcessor.MAX_BYTES);
        assertThat(exact).hasSize(2 * 1024 * 1024);
        assertThat(decode(processor.process(exact)).getWidth()).isEqualTo(256);

        byte[] over = padPngTo(png(128, 128, Color.ORANGE), (int) ProfileImageProcessor.MAX_BYTES + 1);
        assertThat(rejected(over)).isEqualTo(Reason.TOO_LARGE);
    }

    // ------------------------------------------------------------------ 시그니처

    @Test
    void onlyRealJpegAndPngSignaturesAreAccepted() {
        assertThat(ProfileImageProcessor.detect(jpeg(64, 64, Color.RED))).isEqualTo(ProfileImageProcessor.Format.JPEG);
        assertThat(ProfileImageProcessor.detect(png(64, 64, Color.RED))).isEqualTo(ProfileImageProcessor.Format.PNG);
        assertThat(rejected(GIF)).isEqualTo(Reason.UNSUPPORTED_FORMAT);
        assertThat(rejected(SVG)).isEqualTo(Reason.UNSUPPORTED_FORMAT);
        assertThat(rejected(DISGUISED_TEXT)).isEqualTo(Reason.UNSUPPORTED_FORMAT);
        assertThat(rejected("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII))).isEqualTo(Reason.UNSUPPORTED_FORMAT);
        assertThat(rejected(new byte[] {(byte) 0xFF, (byte) 0xD8})).isEqualTo(Reason.UNSUPPORTED_FORMAT);    // JPEG 앞 2바이트만
        assertThat(rejected(Arrays.copyOf(png(64, 64, Color.RED), 7))).isEqualTo(Reason.UNSUPPORTED_FORMAT);  // PNG 7바이트
        byte[] badPng = png(64, 64, Color.RED);
        badPng[7] = 0;   // 8번째 시그니처 바이트가 다름
        assertThat(rejected(badPng)).isEqualTo(Reason.UNSUPPORTED_FORMAT);
        // BMP는 JDK가 읽을 수 있어도 허용 형식이 아니다
        assertThat(rejected(encode(solid(64, 64, Color.RED, BufferedImage.TYPE_INT_RGB), "bmp"))).isEqualTo(Reason.UNSUPPORTED_FORMAT);
    }

    @Test
    void aSignatureFollowedByGarbageOrATruncatedImageIsUnreadable() {
        byte[] garbageJpeg = new byte[500];
        garbageJpeg[0] = (byte) 0xFF;
        garbageJpeg[1] = (byte) 0xD8;
        garbageJpeg[2] = (byte) 0xFF;
        assertThat(rejected(garbageJpeg)).isEqualTo(Reason.UNREADABLE);

        byte[] pngHeaderOnly = Arrays.copyOf(png(64, 64, Color.RED), 8);
        assertThat(rejected(pngHeaderOnly)).isEqualTo(Reason.UNREADABLE);

        byte[] fullJpeg = jpeg(200, 200, Color.BLUE);
        assertThat(rejected(Arrays.copyOf(fullJpeg, fullJpeg.length / 2))).isEqualTo(Reason.UNREADABLE);
        byte[] fullPng = png(200, 200, Color.BLUE);
        assertThat(rejected(Arrays.copyOf(fullPng, fullPng.length / 2))).isEqualTo(Reason.UNREADABLE);
    }

    // ------------------------------------------------------------------ 해상도

    @Test
    void resolutionBoundariesAre64To4096OnEachSide() throws Rejected {
        assertThat(rejected(png(63, 100, Color.RED))).isEqualTo(Reason.BAD_DIMENSIONS);
        assertThat(rejected(png(100, 63, Color.RED))).isEqualTo(Reason.BAD_DIMENSIONS);
        assertThat(rejected(jpeg(63, 63, Color.RED))).isEqualTo(Reason.BAD_DIMENSIONS);
        assertThat(rejected(png(4097, 64, Color.RED))).isEqualTo(Reason.BAD_DIMENSIONS);
        assertThat(rejected(png(64, 4097, Color.RED))).isEqualTo(Reason.BAD_DIMENSIONS);
        assertThat(decode(processor.process(png(64, 64, Color.RED))).getWidth()).isEqualTo(256);
        assertThat(decode(processor.process(jpeg(4096, 64, Color.RED))).getHeight()).isEqualTo(256);
        assertThat(decode(processor.process(png(4096, 4096, Color.RED))).getWidth()).isEqualTo(256);
    }

    @Test
    void aSmallFileDeclaringAHugeResolutionIsRejectedFromTheHeaderBeforeDecoding() {
        byte[] jpegClaims = patchJpegSize(jpeg(64, 64, Color.GREEN), 60_000, 60_000);
        assertThat(jpegClaims.length).isLessThan(10_000);
        assertThat(rejected(jpegClaims)).isEqualTo(Reason.BAD_DIMENSIONS);
        byte[] pngClaims = patchPngSize(png(64, 64, Color.GREEN), 100_000, 100_000);
        assertThat(rejected(pngClaims)).isEqualTo(Reason.BAD_DIMENSIONS);
        // 허용 범위 안의 큰 해상도를 선언했지만 데이터가 부족하면 디코딩 실패
        assertThat(rejected(patchPngSize(png(64, 64, Color.GREEN), 4096, 4096))).isEqualTo(Reason.UNREADABLE);
        assertThat(rejected(patchJpegSize(jpeg(64, 64, Color.GREEN), 4096, 4096))).isEqualTo(Reason.UNREADABLE);
    }

    // ------------------------------------------------------------------ 재인코딩

    @Test
    void outputIsA256SquareJpegWithoutExifIccOrComments() throws Rejected {
        byte[] withMeta = withJpegSegment(withJpegSegment(jpeg(300, 200, Color.MAGENTA), 0xE1, fakeExifPayload()),
                0xFE, "secret comment".getBytes(StandardCharsets.US_ASCII));
        assertThat(jpegMarkers(withMeta)).contains(0xE1, 0xFE);

        byte[] out = processor.process(withMeta);
        assertThat(ProfileImageProcessor.detect(out)).isEqualTo(ProfileImageProcessor.Format.JPEG);
        BufferedImage img = decode(out);
        assertThat(img.getWidth()).isEqualTo(256);
        assertThat(img.getHeight()).isEqualTo(256);
        List<Integer> markers = jpegMarkers(out);
        assertThat(markers).doesNotContain(0xE1, 0xE2, 0xFE);   // EXIF·XMP(APP1), ICC(APP2), 주석(COM) 없음
        assertThat(markers.stream().filter(m -> m >= 0xE1 && m <= 0xEF)).isEmpty();   // JFIF(APP0) 외 APPn 없음
        assertThat(contains(out, "Exif".getBytes(StandardCharsets.US_ASCII))).isFalse();
        assertThat(contains(out, "secret".getBytes(StandardCharsets.US_ASCII))).isFalse();
        assertThat(contains(out, "GPS".getBytes(StandardCharsets.US_ASCII))).isFalse();
        assertThat(out.length).isLessThan(64 * 1024);
    }

    @Test
    void transparentPngBecomesWhite() throws Rejected {
        BufferedImage img = decode(processor.process(transparentPng(100, 100)));
        for (int[] p : new int[][] {rgb(img, 0, 0), rgb(img, 128, 128), rgb(img, 255, 255)}) {
            assertThat(p[0]).isGreaterThanOrEqualTo(250);
            assertThat(p[1]).isGreaterThanOrEqualTo(250);
            assertThat(p[2]).isGreaterThanOrEqualTo(250);
        }
    }

    @Test
    void theCenterSquareIsKept() throws Rejected {
        BufferedImage wide = decode(processor.process(stripesPng(100, 100)));   // 300×100 → 가운데 100×100(초록)
        for (int x : new int[] {5, 128, 250}) {
            int[] p = rgb(wide, x, 128);
            assertThat(p[1]).as("x=%d", x).isGreaterThan(200);
            assertThat(p[0]).as("x=%d", x).isLessThan(60);
            assertThat(p[2]).as("x=%d", x).isLessThan(60);
        }
    }

    @Test
    void grayscaleAndPaletteImagesAreConvertedToRgb() throws Rejected {
        byte[] gray = encode(solid(80, 80, Color.GRAY, BufferedImage.TYPE_BYTE_GRAY), "png");
        byte[] palette = encode(solid(80, 80, Color.RED, BufferedImage.TYPE_BYTE_INDEXED), "png");
        assertThat(decode(processor.process(gray)).getWidth()).isEqualTo(256);
        assertThat(decode(processor.process(palette)).getWidth()).isEqualTo(256);
    }

    @Test
    void rejectionsDoNotCarryInputContent() {
        assertThatThrownBy(() -> processor.process(DISGUISED_TEXT)).isInstanceOf(Rejected.class)
                .hasMessage("UNSUPPORTED_FORMAT").hasNoCause();
    }
}

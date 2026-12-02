package com.zdan.paimengaicodemother.service;

import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.manager.CosManager;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class UserProfileValidationTest {
    private static final String FAMILY = "👨‍👩‍👧‍👦";
    private static final String SCOTLAND_FLAG = "🏴\uDB40\uDC67\uDB40\uDC62\uDB40\uDC73"
            + "\uDB40\uDC63\uDB40\uDC74\uDB40\uDC7F";

    @ParameterizedTest
    @MethodSource("validNames")
    void normalizesAndCountsExtendedGraphemes(String input, String expected) {
        assertThat(ProfileService.normalizeName(input)).isEqualTo(expected);
    }

    static Stream<Arguments> validNames() {
        return Stream.of(
                Arguments.of("\t \u00A0\u3000派蒙\u2029\uFEFF", "派蒙"),
                Arguments.of("  Paimeng  ", "Paimeng"),
                Arguments.of("e\u0301", "e\u0301"),
                Arguments.of(FAMILY.repeat(20), FAMILY.repeat(20)),
                Arguments.of("علی\u200Cرضا", "علی\u200Cرضا"),
                Arguments.of(SCOTLAND_FLAG, SCOTLAND_FLAG),
                Arguments.of("🇨🇳".repeat(20), "🇨🇳".repeat(20)),
                Arguments.of("a" + "\u0301".repeat(255), "a" + "\u0301".repeat(255)));
    }

    @ParameterizedTest
    @MethodSource("invalidNames")
    void rejectsNamesOutsideTheVisibleOrStorageLimits(String name) {
        assertThatThrownBy(() -> ProfileService.normalizeName(name)).isInstanceOf(BusinessException.class);
    }

    static Stream<String> invalidNames() {
        return Stream.of(null, "\t \u00A0\u3000\u2028\uFEFF", "\u200B\u200D", "a\u0000b", "a\uD83D",
                "A\u200B", "A\uFEFFB", "A\u202EB", "A\uDB40\uDC67",
                FAMILY.repeat(21), "a" + "\u0301".repeat(256));
    }

    @ParameterizedTest
    @ValueSource(strings = {"png", "jpeg"})
    void publishesOnlyReencodedPixels(String format) throws IOException {
        byte[] valid = raster(format, 32, 32);
        byte[] extra = "private metadata appended after the image".getBytes(StandardCharsets.UTF_8);
        byte[] input = Arrays.copyOf(valid, valid.length + extra.length);
        System.arraycopy(extra, 0, input, valid.length, extra.length);

        byte[] encoded = ProfileAvatar.read(file("image/" + format, input));
        var output = ImageIO.read(new ByteArrayInputStream(encoded));
        var decoded = ImageIO.read(new ByteArrayInputStream(valid));

        assertThat(output.getWidth()).isEqualTo(32);
        assertThat(output.getHeight()).isEqualTo(32);
        assertThat(output.getRGB(0, 0, 32, 32, null, 0, 32))
                .isEqualTo(decoded.getRGB(0, 0, 32, 32, null, 0, 32));
        assertThat(new String(encoded, StandardCharsets.ISO_8859_1))
                .startsWith("\u0089PNG")
                .doesNotContain(new String(extra, StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @MethodSource("invalidFiles")
    void rejectsInvalidImagesBeforeTouchingCosOrDatabase(MockMultipartFile file) {
        var dataSource = mock(DataSource.class);
        var cos = mock(CosManager.class);
        var profiles = new ProfileService(dataSource, cos);

        assertThatThrownBy(() -> profiles.save(1L, "派蒙", "UPLOAD", file))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(dataSource, cos);
    }

    static Stream<MockMultipartFile> invalidFiles() throws IOException {
        byte[] png = raster("png", 32, 32);
        return Stream.of(file("image/png", new byte[0]),
                file("image/png", new byte[5 * 1024 * 1024 + 1]),
                file("image/png", "<svg></svg>".getBytes(StandardCharsets.UTF_8)),
                file("image/svg+xml", png),
                file("image/jpeg", png),
                file("image/png", Arrays.copyOf(png, 35)),
                file("image/png", raster("png", 32, 31)),
                file("image/png", raster("png", 1025, 1025)));
    }

    @Test
    void rejectsFileOutsideUploadModeAndUploadWithoutFile() {
        var dataSource = mock(DataSource.class);
        var cos = mock(CosManager.class);
        var profiles = new ProfileService(dataSource, cos);
        var empty = file("image/png", new byte[0]);

        assertThatThrownBy(() -> profiles.save(1L, "派蒙", "KEEP", empty)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> profiles.save(1L, "派蒙", "DEFAULT", empty)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> profiles.save(1L, "派蒙", "UPLOAD", null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> profiles.save(1L, "派蒙", "invalid", null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> profiles.save(1L, "派蒙", null, null)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dataSource, cos);
    }

    static MockMultipartFile avatar() throws IOException {
        return file("image/png", raster("png", 32, 32));
    }

    private static MockMultipartFile file(String mime, byte[] bytes) {
        return new MockMultipartFile("file", "avatar", mime, bytes);
    }

    private static byte[] raster(String format, int width, int height) throws IOException {
        int type = "png".equals(format) ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        var image = new BufferedImage(width, height, type);
        image.setRGB(0, 0, 0x9a49172a);
        var output = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, format, output)).isTrue();
        return output.toByteArray();
    }
}

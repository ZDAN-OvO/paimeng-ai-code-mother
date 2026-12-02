package com.zdan.paimengaicodemother.service;

import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.springframework.web.multipart.MultipartFile;

final class ProfileAvatar {
    static final String PNG = "image/png";
    private static final String JPEG = "image/jpeg";
    private static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final int MAX_EDGE = 1024;

    private ProfileAvatar() {
    }

    static byte[] read(MultipartFile file) {
        if (file.isEmpty() || file.getSize() > MAX_BYTES) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请选择 5MB 以内的裁剪头像");
        }
        String mimeType = file.getContentType();
        if (!PNG.equalsIgnoreCase(mimeType) && !JPEG.equalsIgnoreCase(mimeType)) {
            throw invalidImage();
        }
        return encodePng(decode(file, mimeType));
    }

    private static BufferedImage decode(MultipartFile file, String mimeType) {
        try (var stream = file.getInputStream(); var input = new MemoryCacheImageInputStream(stream)) {
            String format = PNG.equalsIgnoreCase(mimeType) ? "png" : "jpeg";
            var readers = ImageIO.getImageReadersByFormatName(format);
            if (!readers.hasNext()) {
                throw new IllegalStateException("缺少头像图像读取器：" + format);
            }
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < 1 || width > MAX_EDGE || height != width) {
                    throw new BusinessException(ErrorCode.PARAMS_ERROR, "头像须为边长不超过 1024 像素的正方形");
                }
                reader.addIIOReadWarningListener((source, warning) -> {
                    throw invalidImage();
                });
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException error) {
            throw invalidImage();
        }
    }

    private static byte[] encodePng(BufferedImage image) {
        // 从解码后的像素生成公开文件，丢弃输入的元数据和附加内容。
        int size = image.getWidth();
        var pixels = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        pixels.setRGB(0, 0, size, size, image.getRGB(0, 0, size, size, null, 0, size), 0, size);
        var bytes = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            if (!ImageIO.write(pixels, "png", output)) {
                throw new IllegalStateException("缺少头像 PNG 编码器");
            }
        } catch (IOException error) {
            throw new IllegalStateException("无法编码头像", error);
        }
        return bytes.toByteArray();
    }

    private static BusinessException invalidImage() {
        return new BusinessException(ErrorCode.PARAMS_ERROR, "请选择可解码且格式正确的 PNG 或 JPEG 头像");
    }
}

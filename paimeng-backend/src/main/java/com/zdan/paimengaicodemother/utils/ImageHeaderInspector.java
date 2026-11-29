package com.zdan.paimengaicodemother.utils;

import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import java.util.zip.CRC32;

public final class ImageHeaderInspector {
    public static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final int MAX_EDGE = 16_000;
    private static final long MAX_PIXELS = 40_000_000;

    private ImageHeaderInspector() {
    }

    public static Header inspect(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请选择 5MB 以内的图片");
        }
        try {
            if (bytes.length >= 8 && u8(bytes, 0) == 137 && is(bytes, 1, "PNG")
                    && be32(bytes, 4) == 0x0d0a1a0aL) {
                return png(bytes);
            }
            if (bytes.length >= 2 && be16(bytes, 0) == 0xffd8) {
                return jpeg(bytes);
            }
            if (is(bytes, 0, "GIF87a") || is(bytes, 0, "GIF89a")) {
                return gif(bytes);
            }
            if (is(bytes, 0, "RIFF") && is(bytes, 8, "WEBP")) {
                return webp(bytes);
            }
        } catch (IndexOutOfBoundsException ignored) {
            // 截断的图片头和其他无效图片返回相同错误。
        }
        throw invalid();
    }

    private static Header png(byte[] bytes) {
        require(bytes.length >= 33 && be32(bytes, 8) == 13 && is(bytes, 12, "IHDR"));
        CRC32 crc = new CRC32();
        crc.update(bytes, 12, 17);
        require(crc.getValue() == be32(bytes, 29));
        int depth = u8(bytes, 24);
        boolean supported = switch (u8(bytes, 25)) {
            case 0 -> depth == 1 || depth == 2 || depth == 4 || depth == 8 || depth == 16;
            case 2, 4, 6 -> depth == 8 || depth == 16;
            case 3 -> depth == 1 || depth == 2 || depth == 4 || depth == 8;
            default -> false;
        };
        require(supported && u8(bytes, 26) == 0 && u8(bytes, 27) == 0 && u8(bytes, 28) <= 1);
        var image = header("image/png", "png", be32(bytes, 16), be32(bytes, 20));
        boolean hasData = false;
        int offset = 33;
        while (bytes.length - offset >= 12) {
            long length = be32(bytes, offset);
            require(length <= bytes.length - offset - 12L);
            int next = offset + 12 + (int) length;
            if (is(bytes, offset + 4, "IDAT")) {
                hasData |= length > 0;
            } else if (is(bytes, offset + 4, "IEND")) {
                require(hasData && length == 0 && next == bytes.length);
                return image;
            }
            offset = next;
        }
        throw invalid();
    }

    private static Header jpeg(byte[] bytes) {
        int offset = 2;
        Header image = null;
        boolean hasScan = false;
        while (offset < bytes.length) {
            require(u8(bytes, offset++) == 0xff);
            int marker;
            do {
                marker = u8(bytes, offset++);
            } while (marker == 0xff);
            if (marker == 0xd9) {
                require(image != null && hasScan);
                return image;
            }
            require(marker != 0 && marker != 0xd8 && (marker < 0xd0 || marker > 0xd7));
            int length = be16(bytes, offset);
            require(length >= 2 && length <= bytes.length - offset);
            if (marker == 0xc0 || marker == 0xc1 || marker == 0xc2) {
                require(image == null && length >= 11);
                int components = u8(bytes, offset + 7);
                require(components > 0 && length == 8 + 3 * components
                        && (u8(bytes, offset + 2) == 8 || u8(bytes, offset + 2) == 12));
                image = header("image/jpeg", "jpg", be16(bytes, offset + 5), be16(bytes, offset + 3));
            } else if (marker == 0xda) {
                require(image != null && length >= 8 && length < bytes.length - offset);
                require(u8(bytes, offset + 2) > 0 && length == 6 + 2 * u8(bytes, offset + 2));
                offset = jpegScanEnd(bytes, offset + length);
                hasScan = true;
                continue;
            }
            offset += length;
        }
        throw invalid();
    }

    private static int jpegScanEnd(byte[] bytes, int offset) {
        boolean hasData = false;
        while (offset < bytes.length) {
            int start = offset;
            if (u8(bytes, offset++) != 0xff) {
                hasData = true;
                continue;
            }
            int marker;
            do {
                marker = u8(bytes, offset++);
            } while (marker == 0xff);
            if (marker == 0) {
                // 熵编码中的 FF 以 FF 00 存储。重启标记也位于扫描数据内。
                hasData = true;
            } else if (marker < 0xd0 || marker > 0xd7) {
                require(hasData);
                return start;
            }
        }
        throw invalid();
    }

    private static Header gif(byte[] bytes) {
        Header image = header("image/gif", "gif", le16(bytes, 6), le16(bytes, 8));
        int offset = 13 + paletteSize(u8(bytes, 10));
        boolean hasFrame = false;
        while (offset < bytes.length) {
            int marker = u8(bytes, offset++);
            if (marker == 0x3b) {
                require(hasFrame);
                return image;
            }
            if (marker == 0x21) {
                // 扩展块有一个标签，其余数据与图像数据共用子块结构。
                offset++;
            } else {
                require(marker == 0x2c);
                int left = le16(bytes, offset);
                int top = le16(bytes, offset + 2);
                int width = le16(bytes, offset + 4);
                int height = le16(bytes, offset + 6);
                require(width > 0 && height > 0 && left + width <= image.width() && top + height <= image.height());
                offset += 9 + paletteSize(u8(bytes, offset + 8));
                int codeSize = u8(bytes, offset++);
                require(codeSize >= 2 && codeSize <= 8);
                hasFrame = true;
            }
            int length;
            do {
                length = u8(bytes, offset++);
                offset += length;
            } while (length != 0);
        }
        throw invalid();
    }

    private static int paletteSize(int packed) {
        return (packed & 0x80) != 0 ? 3 << ((packed & 7) + 1) : 0;
    }

    private static Header webp(byte[] bytes) {
        require(bytes.length >= 20 && le32(bytes, 4) == bytes.length - 8L);
        Header canvas = null;
        boolean animated = false;
        boolean hasImage = false;
        int offset = 12;
        while (offset < bytes.length) {
            int end = chunkEnd(bytes, offset, bytes.length);
            int size = (int) le32(bytes, offset + 4);
            int data = offset + 8;
            if (is(bytes, offset, "VP8X")) {
                require(offset == 12 && size == 10 && (u8(bytes, data) & 0xc1) == 0
                        && le24(bytes, data + 1) == 0);
                animated = (u8(bytes, data) & 2) != 0;
                canvas = header("image/webp", "webp", le24(bytes, data + 4) + 1, le24(bytes, data + 7) + 1);
            } else if (is(bytes, offset, "ANMF")) {
                require(animated && canvas != null && size >= 24);
                int width = le24(bytes, data + 6) + 1;
                int height = le24(bytes, data + 9) + 1;
                require(2 * le24(bytes, data) + width <= canvas.width()
                        && 2 * le24(bytes, data + 3) + height <= canvas.height());
                inspectWebpFrame(bytes, data + 16, data + size, width, height);
                hasImage = true;
            } else if (is(bytes, offset, "VP8 ") || is(bytes, offset, "VP8L")) {
                require(!animated && !hasImage);
                Header encoded = webpImageHeader(bytes, offset, size);
                require(canvas == null || (encoded.width() == canvas.width() && encoded.height() == canvas.height()));
                canvas = encoded;
                hasImage = true;
            }
            offset = end;
        }
        require(hasImage);
        return canvas;
    }

    private static void inspectWebpFrame(byte[] bytes, int offset, int limit, int width, int height) {
        boolean found = false;
        while (offset < limit) {
            int end = chunkEnd(bytes, offset, limit);
            if (is(bytes, offset, "VP8 ") || is(bytes, offset, "VP8L")) {
                Header frame = webpImageHeader(bytes, offset, (int) le32(bytes, offset + 4));
                require(!found && frame.width() == width && frame.height() == height);
                found = true;
            }
            offset = end;
        }
        require(found);
    }

    private static int chunkEnd(byte[] bytes, int offset, int limit) {
        require(limit - offset >= 8);
        long size = le32(bytes, offset + 4);
        long paddedSize = size + (size & 1);
        require(paddedSize <= limit - offset - 8L);
        return offset + 8 + (int) paddedSize;
    }

    private static Header webpImageHeader(byte[] bytes, int offset, int size) {
        int data = offset + 8;
        if (is(bytes, offset, "VP8L")) {
            require(size >= 5 && u8(bytes, data) == 0x2f);
            long packed = le32(bytes, data + 1);
            require(packed >>> 29 == 0);
            return header("image/webp", "webp", (packed & 0x3fff) + 1, ((packed >>> 14) & 0x3fff) + 1);
        }
        require(size >= 10 && (u8(bytes, data) & 1) == 0 && le24(bytes, data + 3) == 0x2a019d);
        return header("image/webp", "webp", le16(bytes, data + 6) & 0x3fff, le16(bytes, data + 8) & 0x3fff);
    }

    private static Header header(String mime, String extension, long width, long height) {
        require(width > 0 && height > 0);
        if (width > MAX_EDGE || height > MAX_EDGE || width * height > MAX_PIXELS) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "图片单边不能超过 16000 像素，总像素不能超过 4000 万");
        }
        return new Header(mime, extension, (int) width, (int) height);
    }

    private static boolean is(byte[] bytes, int offset, String expected) {
        if (offset + expected.length() > bytes.length) {
            return false;
        }
        for (int i = 0; i < expected.length(); i++) {
            if (u8(bytes, offset + i) != expected.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static int u8(byte[] bytes, int offset) {
        return bytes[offset] & 255;
    }

    private static int be16(byte[] bytes, int offset) {
        return (u8(bytes, offset) << 8) | u8(bytes, offset + 1);
    }

    private static int le16(byte[] bytes, int offset) {
        return u8(bytes, offset) | (u8(bytes, offset + 1) << 8);
    }

    private static int le24(byte[] bytes, int offset) {
        return le16(bytes, offset) | (u8(bytes, offset + 2) << 16);
    }

    private static long le32(byte[] bytes, int offset) {
        return le24(bytes, offset) | ((long) u8(bytes, offset + 3) << 24);
    }

    private static long be32(byte[] bytes, int offset) {
        return ((long) be16(bytes, offset) << 16) | be16(bytes, offset + 2);
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw invalid();
        }
    }

    private static BusinessException invalid() {
        return new BusinessException(ErrorCode.PARAMS_ERROR, "图片损坏或格式不受支持，请使用 PNG、JPEG、WebP 或 GIF");
    }

    public record Header(String mimeType, String extension, int width, int height) {
    }
}

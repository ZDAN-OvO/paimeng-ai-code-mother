package com.zdan.paimengaicodemother.model.vo;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.zdan.paimengaicodemother.model.entity.UserImageAttachment;
import java.util.Set;

public record ChatImageVO(@JsonSerialize(using = ToStringSerializer.class) long id, String url, String mimeType,
                          int sizeBytes, int width, int height) {
    private static final Set<String> TYPES = Set.of("image/png", "image/jpeg", "image/webp", "image/gif");

    public ChatImageVO {
        if (id <= 0 || !contentUrl(id).equals(url) || mimeType == null || !TYPES.contains(mimeType)
                || sizeBytes <= 0 || sizeBytes > 5 * 1024 * 1024 || width <= 0 || width > 16_000
                || height <= 0 || height > 16_000 || (long) width * height > 40_000_000) {
            throw new IllegalArgumentException("图片附件元数据无效");
        }
    }

    public static ChatImageVO of(UserImageAttachment image) {
        return new ChatImageVO(image.id(), contentUrl(image.id()), image.mimeType(), image.sizeBytes(),
                image.width(), image.height());
    }

    public static String contentUrl(long id) {
        return "/api/app/chat/images/" + id + "/content";
    }
}

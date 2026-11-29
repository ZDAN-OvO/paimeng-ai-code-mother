package com.zdan.paimengaicodemother.model.entity;

import java.time.Instant;

public record UserImageAttachment(long id, long userId, Long appId, String objectKey,
                                  String publicObjectKey, String publicUrl, Instant publishedAt,
                                  String mimeType, int sizeBytes, int width, int height) {
}

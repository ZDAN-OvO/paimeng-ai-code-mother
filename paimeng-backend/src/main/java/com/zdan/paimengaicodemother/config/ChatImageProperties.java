package com.zdan.paimengaicodemother.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("paimeng.chat-images")
public record ChatImageProperties(@DefaultValue("") String privateBucket,
                                  @DefaultValue("900") int signExpireSeconds) {
    public ChatImageProperties {
        if (signExpireSeconds <= 0) {
            throw new IllegalArgumentException("图片签名有效期必须大于 0");
        }
    }
}

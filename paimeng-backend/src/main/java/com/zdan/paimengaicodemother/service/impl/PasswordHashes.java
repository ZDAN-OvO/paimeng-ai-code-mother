package com.zdan.paimengaicodemother.service.impl;

import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.util.DigestUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Pattern;

public final class PasswordHashes {
    private static final Pattern LEGACY_MD5 = Pattern.compile("[0-9a-fA-F]{32} *");
    private static final Argon2PasswordEncoder ARGON2 =
            new Argon2PasswordEncoder(16, 32, 1, 19 * 1024, 2);

    private PasswordHashes() {
    }

    public static String legacyHash(String password) {
        // 保持旧版的盐和字节编码，兼容已存的 MD5 哈希。
        return DigestUtils.md5DigestAsHex(("ZDAN-GHN" + password).getBytes());
    }

    static String argon2Hash(String password) {
        return ARGON2.encode(password);
    }

    static boolean isLegacy(String hash) {
        return hash != null && LEGACY_MD5.matcher(hash).matches();
    }

    static boolean matches(String password, String hash) {
        if (isLegacy(hash)) {
            // 旧 SQL 忽略大小写和尾部空格。
            String normalized = hash.substring(0, 32).toLowerCase(Locale.ROOT);
            return MessageDigest.isEqual(legacyHash(password).getBytes(StandardCharsets.US_ASCII),
                    normalized.getBytes(StandardCharsets.US_ASCII));
        }
        return hash != null && hash.startsWith("$argon2id$") && ARGON2.matches(password, hash);
    }
}

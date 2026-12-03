package com.zdan.paimengaicodemother.source.cos;

import java.util.regex.Pattern;

/** 对象键使用完整前缀及受管标识，避免路径别名和权限前缀碰撞。 */
final class PrivateObjectKeys {

    private static final Pattern KEY_PATH = Pattern.compile("[a-zA-Z0-9_-][a-zA-Z0-9._-]*(/[a-zA-Z0-9_-][a-zA-Z0-9._-]*)*");
    private static final int MAX_KEY_BYTES = 850;

    private final String backups;
    private final String tombstones;

    PrivateObjectKeys(String prefix) {
        if (!validPath(prefix) || prefix.length() + "/tombstones/x".length() > MAX_KEY_BYTES) {
            throw new IllegalArgumentException("私有 COS 对象前缀无效");
        }
        this.backups = prefix + "/backups/";
        this.tombstones = prefix + "/tombstones/";
    }

    String forBackup(String key) {
        if (!validPath(key) || (!key.startsWith(backups) && !key.startsWith(tombstones))) {
            throw new IllegalArgumentException("对象键不在备份角色的受管前缀内");
        }
        return key;
    }

    String forCleanup(String key) {
        if (!validPath(key) || !key.startsWith(backups)) {
            throw new IllegalArgumentException("对象键不在清理角色的受管前缀内");
        }
        return key;
    }

    private static boolean validPath(String path) {
        return path != null && path.length() <= MAX_KEY_BYTES && KEY_PATH.matcher(path).matches();
    }
}

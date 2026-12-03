package com.zdan.paimengaicodemother.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

public final class AgentMemory {
    public static final int MAX_DOCUMENT_BYTES = 4096;

    private AgentMemory() {
    }

    public enum Mode {
        LEGACY("legacy"), ENABLED("enabled"), READ_ONLY("read-only");

        private final String wireValue;

        Mode(String wireValue) {
            this.wireValue = wireValue;
        }

        @JsonValue
        public String wireValue() {
            return wireValue;
        }

        public static Mode fromWire(String value) {
            for (Mode mode : values()) {
                if (mode.wireValue.equals(value)) {
                    return mode;
                }
            }
            throw new IllegalArgumentException("未知的 Agent 记忆模式");
        }
    }

    public enum Region {
        APP("app", "应用长期记忆"),
        USER_PREFERENCE("userPreference", "个人偏好"),
        USER_PORTRAIT("userPortrait", "用户画像");

        private final String wireValue;
        private final String label;

        Region(String wireValue, String label) {
            this.wireValue = wireValue;
            this.label = label;
        }

        @JsonValue
        public String wireValue() {
            return wireValue;
        }

        public String label() {
            return label;
        }
    }

    public enum Operation {
        ADD("add", "新增"), CORRECT("correct", "更正"), FORGET("forget", "忘记"),
        MERGE("merge", "合并"), COMPRESS("compress", "压缩"), EVICT("evict", "淘汰");

        private final String wireValue;
        private final String label;

        Operation(String wireValue, String label) {
            this.wireValue = wireValue;
            this.label = label;
        }

        @JsonValue
        public String wireValue() {
            return wireValue;
        }

        public String label() {
            return label;
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Document(String text, BigInteger version) {
        public static boolean validText(String text) {
            return text != null && text.length() <= MAX_DOCUMENT_BYTES && text.indexOf(0) < 0
                    && StandardCharsets.UTF_8.newEncoder().canEncode(text)
                    && text.getBytes(StandardCharsets.UTF_8).length <= MAX_DOCUMENT_BYTES;
        }
    }

    public record Snapshot(Mode mode, Document app, Document userPreference, Document userPortrait) {
        public Document document(Region region) {
            return switch (region) {
                case APP -> app;
                case USER_PREFERENCE -> userPreference;
                case USER_PORTRAIT -> userPortrait;
            };
        }
    }

    public record Stage(Region region, Operation operation) {
    }

    public record Change(Region region, BigInteger version, String text) {
    }
}

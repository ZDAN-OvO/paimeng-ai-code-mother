package com.zdan.paimengaicodemother.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.regex.Pattern;

final class ProcessRecord {
    static final int MAX_ITEMS = 500;
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final int MAX_DETAIL_BYTES = 512 * 1024;
    static final int MAX_REPLY = 2000;
    static final int MAX_SUMMARY = 500;
    static final int MAX_TOOL_NAME = 128;
    static final int MAX_TARGET_BYTES = 1024;
    private static final Set<String> TOOLS = Set.of("writeFile", "readFile", "modifyFile", "deleteFile", "readDir",
            "searchWeb", "fetchWebPage", "searchImages", "publishImage");
    private static final Set<String> STATUSES = Set.of("running", "completed", "failed", "cancelled");
    private static final Set<String> STAGES = Set.of("install", "build", "workspace", "container");
    private static final Set<String> FORMATS = Set.of("code", "json", "text");
    private static final Pattern AUDIT_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final String TRUNCATED = "\n…（详情已截断）";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MARKER_BYTES = bytes(TextNode.valueOf(TRUNCATED)) - 2;

    private ProcessRecord() {
    }

    static String compact(JsonNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("执行过程序列化失败", error);
        }
    }

    static int bytes(JsonNode node) {
        // 先生成字符串，再编码为 UTF-8，保留非 BMP 字符的四字节编码。
        return utf8(compact(node));
    }

    static int utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    static String limitUtf8(String text, int maxBytes) {
        int bytes = 0;
        int end = 0;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            bytes += characterBytes(cp);
            if (bytes > maxBytes) {
                break;
            }
            end += Character.charCount(cp);
        }
        return text.substring(0, end);
    }

    private static int characterBytes(int cp) {
        return cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
    }

    private static String clipDetailText(String original, int available, String field) {
        if (available < MARKER_BYTES) {
            return "";
        }
        int bytes = MARKER_BYTES;
        int rawBytes = utf8(TRUNCATED);
        int codePoints = TRUNCATED.codePointCount(0, TRUNCATED.length());
        int maxRawBytes = "arguments".equals(field) ? 65536 : Integer.MAX_VALUE;
        int maxCodePoints = "output".equals(field) ? 24000 : Integer.MAX_VALUE;
        int end = 0;
        while (end < original.length()) {
            int cp = original.codePointAt(end);
            bytes += switch (cp) {
                case '"', '\\', '\b', '\f', '\n', '\r', '\t' -> 2;
                default -> cp < 0x20 ? 6 : characterBytes(cp);
            };
            rawBytes += characterBytes(cp);
            codePoints++;
            if (bytes > available || rawBytes > maxRawBytes || codePoints > maxCodePoints) {
                break;
            }
            end += Character.charCount(cp);
        }
        return original.substring(0, end) + TRUNCATED;
    }

    static JsonNode bound(JsonNode value, String outcome) {
        if (value == null || value.isNull()) {
            return value;
        }
        require(value instanceof ObjectNode && value.path("items").isArray(), "执行过程结构无效");
        var record = ((ObjectNode) value).deepCopy();
        fields(record, "version", "startedAt", "finishedAt", "durationMs", "outcome", "items", "truncated");
        require(record.path("version").isIntegralNumber() && record.path("version").canConvertToInt()
                        && record.path("version").intValue() == 1 && outcome.equals(record.path("outcome").textValue())
                        && record.path("durationMs").isIntegralNumber() && record.path("durationMs").canConvertToLong()
                        && record.path("durationMs").longValue() >= 0,
                "执行过程与任务终态不一致");
        flag(record, "truncated");
        timestamp(record, "startedAt");
        timestamp(record, "finishedAt");
        var original = record.path("items");
        var items = record.putArray("items");
        var steps = new Steps();
        var ids = new HashSet<String>();
        for (JsonNode step : original) {
            require(step instanceof ObjectNode, "执行过程步骤结构无效");
            validateStep((ObjectNode) step);
            require(ids.add(step.path("id").textValue()), "执行过程步骤标识重复");
            steps.put((ObjectNode) step);
        }
        int headerBytes = bytes(record);
        int truncatedHeaderBytes = bytes(record.deepCopy().put("truncated", true));
        if (steps.fit(headerBytes, truncatedHeaderBytes, MAX_BYTES)) {
            record.put("truncated", true);
        }
        steps.entries.values().forEach(entry -> items.add(entry.step()));
        return record;
    }

    static JsonNode lightCopy(JsonNode source) {
        if (source == null || source.isNull()) {
            return source;
        }
        JsonNode result = source.deepCopy();
        for (JsonNode step : result.path("items")) {
            if (step instanceof ObjectNode item) {
                item.remove("detail");
            }
        }
        return result;
    }

    static void stop(ObjectNode item) {
        item.put("status", "cancelled").put("summary", "已停止");
        if (hasArguments(item)) {
            ((ObjectNode) item.get("detail")).putNull("output");
        } else {
            if (item.path("target").isTextual() && !item.has("hasDetail")) {
                item.put("target", limitUtf8(item.path("target").textValue(), MAX_TARGET_BYTES));
            }
            item.put("hasDetail", false).putNull("detail");
        }
    }

    private static boolean hasArguments(JsonNode item) {
        return priority(item) == 3 && item.path("detail").path("arguments").isTextual();
    }

    private static boolean protectedArguments(JsonNode item) {
        String status = item.path("status").asText();
        return hasArguments(item) && ("running".equals(status) || "cancelled".equals(status));
    }

    private static int priority(JsonNode step) {
        return switch (step.path("kind").asText()) {
            case "build" -> 4;
            case "reply" -> 1;
            case "tool" -> {
                String name = step.path("toolName").asText();
                if ("agentMemory".equals(name)) {
                    yield 2;
                }
                yield TOOLS.contains(name) && step.path("hasDetail").asBoolean() ? 3 : 0;
            }
            default -> 0;
        };
    }

    static void validateStep(ObjectNode item) {
        text(item, "id", 4096, 4096, false);
        require(!item.path("id").asText().isBlank(), "执行过程步骤标识无效");
        switch (item.path("kind").asText()) {
            case "reply" -> {
                fields(item, "id", "kind", "text", "hasDetail", "detail");
                text(item, "text", MAX_REPLY, Integer.MAX_VALUE, false);
            }
            case "tool" -> {
                fields(item, "id", "kind", "toolName", "label", "target", "summary", "status", "hasDetail", "detail");
                text(item, "toolName", MAX_TOOL_NAME, Integer.MAX_VALUE, true);
                // 旧 Python 的 target 按 500 个字符限制。旧候选恢复时保留原文。
                int targetBytes = item.has("hasDetail") ? MAX_TARGET_BYTES : MAX_SUMMARY * 4;
                text(item, "target", item.has("hasDetail") ? MAX_TARGET_BYTES : MAX_SUMMARY, targetBytes, true);
            }
            case "build" -> {
                fields(item, "id", "kind", "attempt", "label", "summary", "status", "hasDetail", "detail");
                require(!item.hasNonNull("attempt") || (item.path("attempt").isIntegralNumber()
                        && item.path("attempt").canConvertToInt() && item.path("attempt").intValue() > 0),
                        "构建次数无效");
            }
            default -> throw new Invalid("执行过程步骤类型无效");
        }
        text(item, "label", MAX_SUMMARY, Integer.MAX_VALUE, true);
        text(item, "summary", MAX_SUMMARY, Integer.MAX_VALUE, true);
        require(!item.hasNonNull("status") || STATUSES.contains(item.path("status").asText()), "步骤状态无效");
        flag(item, "hasDetail");
        if (item.path("hasDetail").asBoolean()) {
            require(AUDIT_ID.matcher(item.path("id").textValue()).matches() && item.get("detail") instanceof ObjectNode
                            && STATUSES.contains(item.path("status").asText()),
                    "步骤标识无效或缺少审计详情");
            validateDetail(item, (ObjectNode) item.get("detail"));
        } else {
            require(!item.hasNonNull("detail"), "步骤审计标记无效");
        }
    }

    private static void validateDetail(ObjectNode item, ObjectNode detail) {
        flag(detail, "truncated");
        require(detail.has("truncated"), "审计详情缺少截断标记");
        if (priority(item) == 3) {
            fields(detail, "kind", "toolName", "arguments", "output", "outputFormat", "filePath", "truncated");
            require("tool".equals(detail.path("kind").textValue())
                    && item.path("toolName").asText().equals(detail.path("toolName").textValue())
                    && FORMATS.contains(detail.path("outputFormat").asText()) && detail.has("output"),
                    "工具审计详情格式无效");
            text(detail, "arguments", Integer.MAX_VALUE, 65536, false);
            text(detail, "output", 24000, Integer.MAX_VALUE, true);
            text(detail, "filePath", Integer.MAX_VALUE, 1024, true);
            require(!protectedArguments(item) || detail.path("output").isNull(), "未完成的工具步骤包含输出");
            String tool = detail.path("toolName").asText();
            String format = detail.path("outputFormat").asText();
            if ("code".equals(format)) {
                require("readFile".equals(tool) && detail.hasNonNull("filePath"), "代码输出缺少来源文件");
            } else if ("json".equals(format)) {
                require(("searchWeb".equals(tool) || "searchImages".equals(tool))
                        && detail.hasNonNull("output"), "工具不支持结构化输出");
                try {
                    require(!JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(detail.path("output").textValue()).isMissingNode(), "工具步骤 JSON 输出无效");
                } catch (JsonProcessingException error) {
                    throw new Invalid("工具步骤 JSON 输出无效");
                }
            }
        } else if (priority(item) == 4) {
            fields(detail, "kind", "stage", "log", "truncated");
            require("build".equals(detail.path("kind").textValue()) && detail.has("log") && detail.has("stage")
                    && (detail.path("stage").isNull() || STAGES.contains(detail.path("stage").asText())),
                    "构建审计详情格式无效");
            text(detail, "log", Integer.MAX_VALUE, 204800, true);
            require(!"cancelled".equals(item.path("status").asText()) && (!"running".equals(item.path("status").asText())
                    || (detail.path("stage").isNull() && detail.path("log").isNull() && !detail.path("truncated").asBoolean())),
                    "未完成的构建包含日志");
        } else {
            throw new Invalid("步骤类型不支持审计详情");
        }
    }

    private static void fields(ObjectNode node, String... allowed) {
        Set<String> names = Set.of(allowed);
        node.fieldNames().forEachRemaining(field -> require(names.contains(field), "执行过程包含未约束的字段"));
    }

    private static void flag(JsonNode node, String field) {
        require(!node.has(field) || node.path(field).isBoolean(), "执行过程标记格式无效");
    }

    private static void timestamp(JsonNode node, String field) {
        text(node, field, 40, 40, false);
        try {
            OffsetDateTime.parse(node.path(field).textValue());
        } catch (DateTimeParseException error) {
            throw new Invalid("执行过程时间格式无效");
        }
    }

    private static void text(JsonNode node, String field, int maxCodePoints, int maxBytes, boolean optional) {
        JsonNode value = node.path(field);
        if (optional && (value.isNull() || value.isMissingNode())) {
            return;
        }
        require(value.isTextual(), "执行过程文本格式无效");
        String text = value.textValue();
        require(text.codePointCount(0, text.length()) <= maxCodePoints && utf8(text) <= maxBytes
                        && text.codePoints().noneMatch(cp -> cp == 0 || (cp >= 0xd800 && cp <= 0xdfff)),
                "执行过程文本超限或含无效字符");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new Invalid(message);
        }
    }

    static final class Invalid extends RuntimeException {
        Invalid(String message) {
            super(message);
        }
    }

    record Entry(long order, ObjectNode step, int bytes, int detailBytes) {
        Entry(long order, ObjectNode step) {
            this(order, step, ProcessRecord.bytes(step),
                    step.hasNonNull("detail") ? ProcessRecord.bytes(step.get("detail")) : 0);
        }
    }

    static final class Steps {
        final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();
        private int itemBytes;
        private long sequence;
        private boolean countTruncated;

        Steps() {
        }

        Steps(Steps previous) {
            entries.putAll(previous.entries);
            itemBytes = previous.itemBytes;
            sequence = previous.sequence;
            countTruncated = previous.countTruncated;
        }

        void put(ObjectNode step) {
            String id = step.path("id").asText();
            Entry current = entries.get(id);
            if (current != null) {
                replace(id, new Entry(current.order(), step));
                return;
            }
            if (entries.size() == MAX_ITEMS) {
                countTruncated = true;
                String victim = victim(Math.min(3, priority(step)), false);
                if (victim == null) {
                    return;
                }
                remove(victim);
            }
            replace(id, new Entry(++sequence, step));
        }

        // headerBytes 包含空 items 数组，步骤只需另计每项及项间逗号。
        boolean fit(int headerBytes, int truncatedHeaderBytes, int budget) {
            boolean oversized = entries.values().stream().anyMatch(entry -> entry.detailBytes() > MAX_DETAIL_BYTES);
            if (!oversized && size(countTruncated ? truncatedHeaderBytes : headerBytes) <= budget) {
                return countTruncated;
            }
            for (var item : entries.entrySet()) {
                Entry entry = item.getValue();
                if (entry.detailBytes() <= MAX_DETAIL_BYTES && size(truncatedHeaderBytes) <= budget) {
                    continue;
                }
                if (priority(entry.step()) != 3 || protectedArguments(entry.step())) {
                    require(entry.detailBytes() <= MAX_DETAIL_BYTES, "构建或保留参数的详情超限");
                    continue;
                }
                for (String field : new String[] {"output", "arguments"}) {
                    Entry latest = item.getValue();
                    int excess = Math.max(size(truncatedHeaderBytes) - budget, latest.detailBytes() - MAX_DETAIL_BYTES);
                    if (excess <= 0) {
                        break;
                    }
                    String original = latest.step().path("detail").path(field).asText("");
                    if (!original.isEmpty()) {
                        replace(item.getKey(), trim(latest, field, original, excess));
                    }
                }
                require(item.getValue().detailBytes() <= MAX_DETAIL_BYTES, "步骤详情超限");
            }
            while (size(truncatedHeaderBytes) > budget) {
                String victim = victim(3, true);
                require(victim != null, "执行过程超出可裁剪预算");
                remove(victim);
            }
            return true;
        }

        private static Entry trim(Entry entry, String field, String original, int excess) {
            var step = entry.step().deepCopy();
            var detail = (ObjectNode) step.get("detail");
            detail.put(field, "").put("truncated", true);
            if ("output".equals(field) && "json".equals(detail.path("outputFormat").asText())) {
                detail.put("outputFormat", "text");
            }
            detail.put(field, clipDetailText(original, entry.bytes() - excess - ProcessRecord.bytes(step), field));
            return new Entry(entry.order(), step);
        }

        private String victim(int ceiling, boolean preserveArguments) {
            String result = null;
            for (var item : entries.entrySet()) {
                int priority = priority(item.getValue().step());
                if (priority <= ceiling && (!preserveArguments || !protectedArguments(item.getValue().step()))) {
                    result = item.getKey();
                    ceiling = priority - 1;
                    if (priority == 0) {
                        break;
                    }
                }
            }
            return result;
        }

        private int size(int headerBytes) {
            return headerBytes + itemBytes + Math.max(0, entries.size() - 1);
        }

        private void replace(String id, Entry entry) {
            Entry previous = entries.put(id, entry);
            itemBytes += entry.bytes() - (previous == null ? 0 : previous.bytes());
        }

        private void remove(String id) {
            itemBytes -= entries.remove(id).bytes();
        }
    }
}

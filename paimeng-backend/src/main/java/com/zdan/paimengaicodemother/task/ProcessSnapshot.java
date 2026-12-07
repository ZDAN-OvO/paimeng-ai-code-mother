package com.zdan.paimengaicodemother.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

final class ProcessSnapshot {
    static final String STEP_KEY_PREFIX = "step:";
    private static final int MAX_INDEX_OVERHEAD = ProcessRecord.MAX_ITEMS
            * (STEP_KEY_PREFIX.length() + Long.toString(Long.MAX_VALUE).length() + 1);

    private ProcessRecord.Steps steps = new ProcessRecord.Steps();
    private final Instant startedAt;
    private final int headerBytes;
    private boolean truncated;
    private JsonNode buildResult;

    ProcessSnapshot(Instant startedAt) {
        this.startedAt = startedAt;
        // 预留完整终态包络，恢复时由 PostgreSQL 的任务时间补齐。
        var record = header("cancelled", startedAt).put("durationMs", Long.MAX_VALUE)
                .put("finishedAt", "9999-12-31T23:59:59.999999999Z").put("truncated", true);
        headerBytes = ProcessRecord.bytes(record);
    }

    JsonNode buildResult() {
        return buildResult;
    }

    Delta accept(JsonNode data) {
        String phase = data.path("phase").asText();
        String kind = switch (phase) {
            case "process_reply" -> "reply";
            case "tool_running", "tool_completed", "tool_failed" -> "tool";
            case "building", "repairing" -> "build";
            default -> null;
        };
        if (kind == null) {
            return null;
        }
        String id = data.path("itemId").asText();
        if (id.isBlank()) {
            // 兼容升级前写入 Redis 的工具和构建事件。
            id = switch (kind) {
                case "tool" -> data.hasNonNull("toolCallId") ? "tc-" + data.path("toolCallId").asText() : "";
                case "build" -> "bld-" + data.path("attempt").asInt(1);
                default -> "";
            };
        }
        if (id.isBlank()) {
            return null;
        }
        var original = steps.entries;
        var previous = original.get(id);
        var item = previous == null ? JsonNodeFactory.instance.objectNode().put("id", id).put("kind", kind)
                : previous.step().deepCopy();
        switch (kind) {
            case "reply" -> copyFields(data, item, "text");
            case "tool" -> {
                copyFields(data, item, "toolName", "label", "target", "summary");
                item.put("status", phase.substring("tool_".length()));
            }
            case "build" -> {
                copyFields(data, item, "attempt", "label", "status", "summary");
                if (!item.hasNonNull("status")) {
                    item.put("status", "running");
                }
            }
        }
        // 实时详情独立于 Redis 浏览器额度。只处理事件中显式提供的详情。
        if (data.has("hasDetail")) {
            copyFields(data, item, "hasDetail");
            item.remove("detail");
            if (!data.path("detailDeferred").asBoolean()) {
                copyFields(data, item, "detail");
            } else {
                // 旧流回放只恢复状态。当代写入总有独立副本。
                item.put("hasDetail", false);
            }
        }
        limitText(item, "text", ProcessRecord.MAX_REPLY);
        limitText(item, "summary", ProcessRecord.MAX_SUMMARY);
        ProcessRecord.validateStep(item);

        JsonNode changedBuild = null;
        if ("build".equals(kind) && data.path("buildResult").isObject()) {
            changedBuild = data.get("buildResult");
        }
        var next = new ProcessRecord.Steps(steps);
        next.put(item);
        var latestBuild = changedBuild == null ? buildResult : changedBuild;
        int recoveryHeader = headerBytes + MAX_INDEX_OVERHEAD
                + (latestBuild == null ? 0 : ProcessRecord.bytes(latestBuild));
        truncated |= next.fit(recoveryHeader, recoveryHeader, ProcessRecord.MAX_BYTES);
        steps = next;
        buildResult = latestBuild;
        var removed = original.entrySet().stream()
                .filter(entry -> !steps.entries.containsKey(entry.getKey()))
                .map(Map.Entry::getKey).toList();
        var updated = steps.entries.entrySet().stream()
                .filter(entry -> original.get(entry.getKey()) != entry.getValue())
                .map(Map.Entry::getValue).toList();
        return new Delta(removed, updated, changedBuild, truncated);
    }

    void restore(Map<String, String> fields, ObjectMapper mapper) {
        try {
            truncated = Boolean.parseBoolean(fields.get("truncated"));
            if (fields.containsKey("buildResult")) {
                buildResult = mapper.readTree(fields.get("buildResult"));
            }
            var ordered = fields.entrySet().stream().filter(entry -> entry.getKey().startsWith(STEP_KEY_PREFIX))
                    .sorted(Comparator.comparingLong(entry -> stepOrder(entry.getValue()))).toList();
            for (var entry : ordered) {
                String value = entry.getValue();
                var item = (ObjectNode) mapper.readTree(value.substring(value.indexOf('\n') + 1));
                item.put("id", entry.getKey().substring(STEP_KEY_PREFIX.length()));
                ProcessRecord.validateStep(item);
                steps.put(item);
            }
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法恢复任务过程快照", error);
        }
    }

    private static long stepOrder(String value) {
        return Long.parseLong(value.substring(0, value.indexOf('\n')));
    }

    ObjectNode finish(String outcome) {
        var record = header(outcome, Instant.now());
        if (truncated) {
            record.put("truncated", true);
        }
        var items = record.withArray("items");
        for (var entry : steps.entries.values()) {
            var item = entry.step().deepCopy();
            if ("cancelled".equals(outcome) && "running".equals(item.path("status").asText())) {
                ProcessRecord.stop(item);
            }
            items.add(item);
        }
        return (ObjectNode) ProcessRecord.bound(record, outcome);
    }

    private ObjectNode header(String outcome, Instant now) {
        var record = JsonNodeFactory.instance.objectNode().put("version", 1).put("startedAt", startedAt.toString())
                .put("finishedAt", now.toString()).put("durationMs", Math.max(0, Duration.between(startedAt, now).toMillis()))
                .put("outcome", outcome);
        record.putArray("items");
        return record;
    }

    static void copyFields(JsonNode source, ObjectNode target, String... fields) {
        for (String field : fields) {
            if (source.has(field)) {
                target.set(field, source.get(field));
            }
        }
    }

    static void limitText(ObjectNode node, String field, int maxCodePoints) {
        JsonNode value = node.path(field);
        if (value.isTextual()) {
            String text = value.textValue();
            if (text.codePointCount(0, text.length()) > maxCodePoints) {
                node.put(field, text.substring(0, text.offsetByCodePoints(0, maxCodePoints)));
            }
        }
    }

    record Delta(List<String> removed, List<ProcessRecord.Entry> updated, JsonNode buildResult, boolean truncated) {
    }
}

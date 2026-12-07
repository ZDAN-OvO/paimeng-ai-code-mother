package com.zdan.paimengaicodemother.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProcessDetailBudgetTest {
    private static final ObjectMapper mapper = new ObjectMapper();

    @Test
    void matchesPythonCompactJsonForSupplementaryUnicodeAndEscapes() {
        var sample = mapper.createObjectNode().put("text", "😀中文\"\\\n").put("flag", true).putNull("none");
        assertThat(ProcessRecord.compact(sample)).isEqualTo("{\"text\":\"😀中文\\\"\\\\\\n\",\"flag\":true,\"none\":null}");
        assertThat(ProcessRecord.bytes(sample)).isEqualTo(51);
    }

    @Test
    void countEvictionUsesPriorityAndFifoAndNeverEvictsAnExistingBuild() {
        var stages = new ProcessRecord.Steps();
        for (int i = 1; i < 500; i++) {
            stages.put(audit("tc-" + i, "completed", "{}", "内容"));
        }
        for (int i = 1; i <= 3; i++) {
            stages.put(memory(i));
        }
        assertThat(stages.entries).hasSize(500).containsKeys("tc-1", "tc-499", "agent-memory-3")
                .doesNotContainKeys("agent-memory-1", "agent-memory-2");
        stages.put(audit("tc-500", "completed", "{}", "原文"));
        stages.put(memory(4));
        assertThat(stages.entries).hasSize(500).containsKeys("tc-1", "tc-499", "tc-500")
                .doesNotContainKeys("agent-memory-3", "agent-memory-4");
        stages.put(audit("tc-500", "completed", "{}", "更新"));
        assertThat(stages.entries.get("tc-500").step().at("/detail/output").asText()).isEqualTo("更新");
        assertThat(stages.entries).hasSize(500).containsKey("tc-1");
        stages.put(build(1, "completed", "构建完成"));
        stages.put(audit("tc-501", "completed", "{}", "新增工具"));
        assertThat(stages.entries).hasSize(500).containsKeys("bld-1", "tc-3", "tc-501")
                .doesNotContainKeys("tc-1", "tc-2");

        var builds = new ProcessRecord.Steps();
        for (int i = 1; i <= 501; i++) {
            builds.put(build(i, "completed", "构建完成"));
        }
        assertThat(builds.entries).hasSize(500).containsKeys("bld-1", "bld-500").doesNotContainKey("bld-501");
    }

    @Test
    void countEvictionMarksRecordsWhenOldOrIncomingStepsAreDropped() {
        for (int auditCount : new int[] {499, 500}) {
            var record = record("success");
            for (int i = 1; i <= auditCount; i++) {
                record.withArray("items").add(audit("tc-" + i, "completed", "{}", "内容"));
            }
            for (int i = 1; i <= 3; i++) {
                record.withArray("items").add(memory(i));
            }

            var bounded = ProcessRecord.bound(record, "success");

            assertThat(bounded.path("items")).hasSize(500);
            assertThat(bounded.path("truncated").asBoolean()).isTrue();
            assertThat(ProcessRecord.lightCopy(bounded).path("truncated").asBoolean()).isTrue();
        }
    }

    @Test
    void countEvictionMarksRecoverySnapshotsAndTheirDeltas() {
        var snapshot = new ProcessSnapshot(Instant.now());
        ProcessSnapshot.Delta delta = null;
        for (int i = 1; i <= 501; i++) {
            delta = snapshot.accept(mapper.createObjectNode().put("phase", "process_reply")
                    .put("itemId", "reply-" + i).put("text", "执行中间回复"));
        }

        assertThat(delta.truncated()).isTrue();
        var finished = snapshot.finish("success");
        assertThat(finished.path("items")).hasSize(500);
        assertThat(finished.path("truncated").asBoolean()).isTrue();
    }

    @Test
    void sizeEvictionTrimsOutputThenArgumentsAndKeepsBuildAndStoppedArguments() {
        var steps = new ProcessRecord.Steps();
        var pinnedBuild = build(1, "completed", "完整构建".repeat(20));
        var pinnedTool = audit("tc-3", "cancelled", "已停止参数".repeat(20), null);
        var audit = audit("tc-1", "completed", "{}".repeat(100), "输出".repeat(250));
        var secondAudit = audit("tc-2", "completed", "{}", "较新工具");
        var reply = mapper.createObjectNode().put("id", "reply-1").put("kind", "reply").put("text", "回复".repeat(100));
        var oldTool = mapper.createObjectNode().put("id", "legacy").put("kind", "tool").put("toolName", "exit")
                .put("summary", "旧工具".repeat(40));
        List.of(pinnedBuild, audit, secondAudit, pinnedTool, reply, oldTool).forEach(steps::put);
        int initial = steps.entries.values().stream().mapToInt(ProcessRecord.Entry::bytes).sum();
        assertThat(steps.fit(200, 200, initial + 200 - 500)).isTrue();
        var trimmed = steps.entries.get("tc-1").step().path("detail");
        assertThat(trimmed.path("output").asText()).startsWith("输出").endsWith("\n…（详情已截断）");
        assertThat(trimmed.path("arguments")).isEqualTo(audit.path("detail").path("arguments"));
        assertThat(trimmed.path("outputFormat").asText()).isEqualTo("code");
        assertThat(trimmed.path("truncated").asBoolean()).isTrue();
        int secondBudget = ProcessRecord.bytes(pinnedBuild) + ProcessRecord.bytes(pinnedTool) + 200 + 1;
        assertThat(steps.fit(200, 200, secondBudget)).isTrue();
        assertThat(steps.entries).containsOnlyKeys("bld-1", "tc-3");
        assertThat(steps.entries.get("bld-1").step()).isEqualTo(pinnedBuild);
        assertThat(steps.entries.get("tc-3").step()).isEqualTo(pinnedTool);
        assertThatThrownBy(() -> steps.fit(200, 200, secondBudget - 1))
                .isInstanceOf(ProcessRecord.Invalid.class);
    }

    @Test
    void recordTrimCountsItsMarkerAgainstBothTheJsonAndRawArgumentLimit() {
        var steps = new ProcessRecord.Steps();
        var item = audit("tc-1", "completed", "\\".repeat(65536), null);
        steps.put(item);
        int budget = ProcessRecord.bytes(item) + 199;
        assertThat(steps.fit(200, 200, budget)).isTrue();
        var trimmed = steps.entries.get("tc-1").step();
        assertThat(trimmed.at("/detail/arguments").asText()).endsWith("\n…（详情已截断）");
        assertThat(ProcessRecord.utf8(trimmed.at("/detail/arguments").asText())).isLessThanOrEqualTo(65536);
        assertThat(ProcessRecord.bytes(trimmed) + 200).isLessThanOrEqualTo(budget);
        ProcessRecord.validateStep(trimmed);
    }

    @Test
    void rejectsUnboundedMetadataBeforeBudgetEviction() {
        var record = record("success");
        record.withArray("items").add(audit("tc-1", "completed", "{}", "payload")
                .put("unknown", "x".repeat(ProcessRecord.MAX_BYTES)));
        assertThatThrownBy(() -> ProcessRecord.bound(record, "success")).isInstanceOf(ProcessRecord.Invalid.class)
                .hasMessageContaining("未约束");
        record.withArray("items").removeAll().add(audit("tc-1", "completed", "{}", "payload").put("target", "😀".repeat(257)));
        assertThatThrownBy(() -> ProcessRecord.bound(record, "success")).isInstanceOf(ProcessRecord.Invalid.class)
                .hasMessageContaining("超限");
    }

    @Test
    void cancelFallbackKeepsOnlyRunningToolArgumentsAndStripsBrowserDetails() {
        var snapshot = new ProcessSnapshot(Instant.now());
        snapshot.accept(status(audit("tc-1", "running", "{\"file\":\"index.html\"}", null)));
        snapshot.accept(status(mapper.createObjectNode().put("id", "tc-2").put("kind", "tool")
                .put("toolName", "readFile").put("status", "running")));
        snapshot.accept(status(build(1, "running", null)));
        var record = snapshot.finish("cancelled").put("truncated", true);
        var items = record.path("items");
        assertThat(items).hasSize(3).allMatch(item ->
                item.path("status").asText().equals("cancelled") && item.path("summary").asText().equals("已停止"));
        assertThat(record.at("/items/0/detail/arguments").asText()).isEqualTo("{\"file\":\"index.html\"}");
        assertThat(record.at("/items/0/detail/output").isNull()).isTrue();
        assertThat(record.at("/items/0/hasDetail").asBoolean()).isTrue();
        for (int index = 1; index < 3; index++) {
            assertThat(items.get(index).path("hasDetail").booleanValue()).isFalse();
            assertThat(items.get(index).path("detail").isNull()).isTrue();
        }
        var light = ProcessRecord.lightCopy(record);
        assertThat(light.path("items")).noneMatch(item -> item.has("detail"));
        assertThat(light.at("/items/0/hasDetail").asBoolean()).isTrue();
        assertThat(light.path("truncated").asBoolean()).isTrue();
        assertThat(record.at("/items/0/detail/arguments").isTextual()).isTrue();
    }

    static ObjectNode record(String outcome) {
        var record = mapper.createObjectNode().put("version", 1).put("startedAt", "2026-11-25T12:31:58Z")
                .put("finishedAt", "2026-11-25T12:32:00Z").put("durationMs", 2000).put("outcome", outcome);
        record.putArray("items");
        return record;
    }

    static ObjectNode audit(String id, String status, String args, String output) {
        var item = mapper.createObjectNode().put("id", id).put("kind", "tool").put("toolName", "readFile")
                .put("status", status).put("hasDetail", true);
        item.putObject("detail").put("kind", "tool").put("toolName", "readFile").put("arguments", args)
                .put("output", output).put("outputFormat", "code").put("filePath", "index.html").put("truncated", false);
        return item;
    }

    private ObjectNode memory(int index) {
        return mapper.createObjectNode().put("id", "agent-memory-" + index).put("kind", "tool")
                .put("toolName", "agentMemory").put("status", "completed").put("hasDetail", false);
    }

    static ObjectNode build(int attempt, String status, String log) {
        var item = mapper.createObjectNode().put("id", "bld-" + attempt).put("kind", "build").put("attempt", attempt)
                .put("status", status).put("hasDetail", true);
        item.putObject("detail").put("kind", "build").put("stage", log == null ? null : "build")
                .put("log", log).put("truncated", false);
        return item;
    }

    static ObjectNode status(ObjectNode item) {
        var data = item.deepCopy().put("itemId", item.path("id").asText());
        data.remove(List.of("id", "kind"));
        return data.put("phase", "build".equals(item.path("kind").asText()) ? "building"
                : "tool_" + item.path("status").asText());
    }
}

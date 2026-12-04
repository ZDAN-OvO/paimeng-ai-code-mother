package com.zdan.paimengaicodemother.source.generation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.source.SourceWorkspace.PreparedCommit;
import com.zdan.paimengaicodemother.source.backup.SourceBackupQueue;
import com.zdan.paimengaicodemother.source.generation.SourceGenerationJournal.Operation;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Delivery;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

@Service
public class VersionedSources {
    private static final int MAX_SOURCE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_HISTORY_TEXT = 64 * 1024;
    private static final int MAX_LIST = 1000;
    private static final UUID GUARD_ID = new UUID(0, 0);
    private static final UUID SETTLEMENT_ID = new UUID(0, 1);
    private static final String RECOVERY_CONFLICT = "RECOVERY_CONFLICT";
    private final SourceWorkspaceStore states;
    private final SourceGenerationJournal journal;
    private final SourceContentGuard guard;
    private final SourceBackupQueue backup;
    private final ObjectProvider<Delivery> delivery;
    private final SourceCommitMessage commitMessage;
    private final ObjectMapper json;

    VersionedSources(SourceWorkspaceStore states, SourceGenerationJournal journal,
                     SourceContentGuard guard, SourceBackupQueue backup,
                     ObjectProvider<Delivery> delivery, SourceCommitMessage commitMessage, ObjectMapper json) {
        this.states = states;
        this.journal = journal;
        this.guard = guard;
        this.backup = backup;
        this.delivery = delivery;
        this.commitMessage = commitMessage;
        this.json = json;
    }

    public <T> T locked(SourceWorkspaceState state, Work<T> work) {
        try {
            return states.withActiveWorkspace(state, work::run);
        } catch (IOException error) {
            throw new UncheckedIOException("版本化源码操作等待恢复", error);
        }
    }

    @FunctionalInterface
    public interface Work<T> {
        T run(LockedWorkspace workspace) throws IOException;
    }

    public ObjectNode context(SourceWorkspaceState state, LockedWorkspace workspace, VersionedBuilds builds) throws IOException {
        ObjectNode context = json.createObjectNode().put("draftCommitId", workspace.head())
                .put("draftDirty", !workspace.isClean());
        context.set("latestBuild", builds.latestContext(state));
        return context;
    }

    public JsonNode addDeliveryContext(SourceWorkspaceState state, ObjectNode context) {
        var provider = delivery.getIfAvailable();
        if (provider != null) {
            var info = provider.status(state);
            context.set("currentPreview", json.valueToTree(info.preview()));
            context.set("publication", json.valueToTree(info.publication()));
        }
        return context;
    }

    public JsonNode execute(SourceWorkspaceState state, UUID task, LockedWorkspace workspace,
                            String action, JsonNode request, Ticket ticket) throws IOException {
        if (action.equals("operation")) {
            String kind = requiredText(request, "operation");
            var entry = journal.find(task, kind, operationId(request));
            if (entry == null || !List.of("write", "modify", "delete", "restore-file", "restore", "commit", "freeze")
                    .contains(kind)) {
                throw error(404, "OPERATION_NOT_FOUND");
            }
            var result = json.createObjectNode().put("status", entry.result() == null ? "pending"
                    : entry.result().hasNonNull("errorCode") ? "discarded" : "succeeded");
            if (entry.result() != null) {
                result.set("result", entry.result());
            }
            return result;
        }
        if (action.equals("read") || action.equals("list") || action.equals("show") || action.equals("diff")
                || action.equals("log")) {
            requireUnblocked(task);
            return query(state, workspace, action, request);
        }
        Objects.requireNonNull(ticket);
        recover(state, task, workspace, ticket);
        return switch (action) {
            case "write", "modify", "delete", "restore-file" ->
                    edit(state, task, workspace, action, operationId(request), request);
            case "commit", "freeze" -> freeze(state, task, workspace, action, operationId(request),
                    fingerprint(request), commitMessage(request), ticket);
            case "restore" -> restore(state, task, workspace, operationId(request), request, ticket);
            default -> throw error(404, "SOURCE_ACTION_NOT_FOUND");
        };
    }

    public String blockedCategory(UUID task) {
        var blocked = journal.find(task, "guard", GUARD_ID);
        return blocked == null || blocked.result() != null ? null : blocked.intent().path("category").asText();
    }

    public JsonNode repairStatus(UUID task) {
        var blocked = journal.find(task, "guard", GUARD_ID);
        if (blocked == null || blocked.result() != null) {
            throw error(404, "SOURCE_REPAIR_NOT_PENDING");
        }
        return blocked.intent();
    }

    public JsonNode repair(UUID task, LockedWorkspace workspace, JsonNode request, Ticket ticket, Runnable fence)
            throws IOException {
        Objects.requireNonNull(ticket);
        UUID id = operationId(request);
        String fingerprint = fingerprint(request);
        var previous = replay(task, "repair", id, fingerprint);
        if (previous != null && previous.result() != null && blockedCategory(task) == null) {
            return previous.result();
        }
        JsonNode blocked = repairStatus(task);
        String path = requiredText(request, "path");
        String revision = optionalText(request, "expectedRevision");
        if (previous == null && (!request.has("expectedRevision") || !path.equals(blocked.path("path").asText())
                || !Objects.equals(revision, optionalText(blocked, "revision"))
                || !Objects.equals(revision, digest(draft(workspace, path))))) {
            throw error(409, "SOURCE_REPAIR_TARGET_CHANGED");
        }
        String replacement = optionalText(request, "content");
        if (!request.has("content")) {
            throw error(400, "INVALID_SOURCE_REQUEST");
        }
        byte[] payload = replacement == null ? null : bytes(replacement);
        checkContent(payload);
        fence.run();
        if (previous == null) {
            var intent = json.createObjectNode().put("path", path).put("before", revision).put("after", digest(payload));
            previous = journal.begin(task, "repair", id, fingerprint, intent, payload);
        }
        JsonNode result = previous.result() == null ? applyEdit(task, workspace, previous) : previous.result();
        // 仅撤销尚未推进 Git 或尚未接受的危险写意图。已经推进的提交仍由原日志核验。
        for (Operation operation : journal.pending(task)) {
            if (operation.kind().equals("guard")) {
                continue;
            }
            boolean superseded = RECOVERY_CONFLICT.equals(blocked.path("category").asText())
                    && operation.id().toString().equals(blocked.path("operationId").asText())
                    && path.equals(operation.intent().path("path").asText());
            if (superseded || (path.equals(operation.intent().path("path").asText())
                    && operation.payload() != null && guard.check(operation.payload()).isPresent())
                    || (operation.intent().has("tree") && Objects.equals(workspace.head(),
                            optionalText(operation.intent(), "parent"))
                            && !workspace.prepareCommit().tree().equals(operation.intent().path("tree").asText()))) {
                journal.finish(task, operation, json.createObjectNode().put("errorCode", "SOURCE_OPERATION_REPAIRED"));
            }
        }
        var next = guard.checkDraft(workspace);
        if (next.isPresent()) {
            var violation = next.get();
            journal.block(task, GUARD_ID, json.createObjectNode().put("path", violation.path())
                    .put("revision", digest(draft(workspace, violation.path())))
                    .put("category", violation.category().name()));
        } else {
            journal.finish(task, journal.find(task, "guard", GUARD_ID), json.createObjectNode().put("repaired", true));
        }
        return result;
    }

    private JsonNode query(SourceWorkspaceState state, LockedWorkspace workspace, String action, JsonNode request)
            throws IOException {
        return switch (action) {
            case "read" -> {
                String path = requiredText(request, "path");
                byte[] bytes = draft(workspace, path);
                if (bytes == null) {
                    throw error(404, "SOURCE_FILE_NOT_FOUND");
                }
                yield fileResult(path, bytes);
            }
            case "list" -> {
                String path = request.path("path").asText("");
                if (!path.isEmpty()) {
                    workspace.validateFilePath(path);
                }
                var result = json.createObjectNode();
                result.set("paths", json.valueToTree(workspace.listDraft().stream()
                        .filter(file -> path.isEmpty() || file.equals(path) || file.startsWith(path + "/"))
                        .filter(file -> guard.check(file.getBytes(StandardCharsets.UTF_8)).isEmpty())
                        .limit(MAX_LIST).toList()));
                yield result;
            }
            case "log" -> history(state, workspace, request);
            case "show" -> {
                String commit = requireCommit(state, workspace, requiredText(request, "commitId"));
                String path = requiredText(request, "path");
                byte[] bytes = historical(workspace, commit, path);
                if (bytes == null) {
                    throw error(404, "SOURCE_FILE_NOT_FOUND");
                }
                yield fileResult(path, bytes);
            }
            case "diff" -> diff(state, workspace, request);
            default -> throw error(404, "SOURCE_ACTION_NOT_FOUND");
        };
    }

    private ObjectNode fileResult(String path, byte[] bytes) {
        checkContent(bytes);
        return json.createObjectNode().put("path", path).put("content", text(bytes)).put("revision", digest(bytes));
    }

    private JsonNode history(SourceWorkspaceState state, LockedWorkspace workspace, JsonNode request) throws IOException {
        int limit = request.path("limit").asInt(20);
        if (limit < 1 || limit > 100) {
            throw error(400, "INVALID_HISTORY_LIMIT");
        }
        String before = optionalText(request, "beforeCommitId");
        var entries = json.createArrayNode();
        for (var revision : journal.page(state, before, limit + 1)) {
            if (!workspace.containsCommit(revision.commitId())) {
                continue;
            }
            if (entries.size() == limit) {
                return json.createObjectNode().put("nextBeforeCommitId", entries.get(entries.size() - 1)
                        .path("commitId").asText()).set("commits", entries);
            }
            var entry = entries.addObject().put("commitId", revision.commitId()).put("revision", revision.revision())
                    .put("kind", revision.kind());
            if (revision.taskId() == null) {
                entry.putNull("taskId");
            } else {
                entry.put("taskId", revision.taskId().toString());
            }
            var info = workspace.commitInfo(revision.commitId());
            byte[] message = info.message().getBytes(StandardCharsets.UTF_8);
            if (guard.check(message).isEmpty()) {
                entry.put("message", info.message().strip());
            }
            entry.put("committedAt", info.committedAt().toString());
            entry.set("parents", json.valueToTree(info.parents()));
        }
        return json.createObjectNode().set("commits", entries);
    }

    private JsonNode diff(SourceWorkspaceState state, LockedWorkspace workspace, JsonNode request) throws IOException {
        String from = requireCommit(state, workspace, requiredText(request, "fromCommitId"));
        String to = requireCommit(state, workspace, requiredText(request, "toCommitId"));
        String path = optionalText(request, "path");
        var files = new LinkedHashSet<String>();
        if (path != null) {
            files.add(path);
        } else {
            files.addAll(workspace.listFiles(from));
            files.addAll(workspace.listFiles(to));
        }
        var result = json.createObjectNode();
        var paths = result.putArray("paths");
        StringBuilder changes = new StringBuilder();
        boolean truncated = false;
        for (String file : files) {
            byte[] before = historical(workspace, from, file);
            byte[] after = historical(workspace, to, file);
            if (Arrays.equals(before, after)) {
                continue;
            }
            checkContent(before);
            checkContent(after);
            if (paths.size() == MAX_LIST) {
                truncated = true;
                break;
            }
            paths.add(file);
            if (changes.length() < MAX_HISTORY_TEXT) {
                String patch = workspace.diffCommits(from, to, file, MAX_HISTORY_TEXT - changes.length());
                if (patch == null) {
                    truncated = true;
                } else {
                    changes.append(patch);
                }
            } else {
                truncated = true;
            }
        }
        return result.put("diff", changes.toString()).put("truncated", truncated);
    }

    private JsonNode edit(SourceWorkspaceState state, UUID task, LockedWorkspace workspace,
                          String kind, UUID id, JsonNode request) throws IOException {
        String fingerprint = fingerprint(request);
        var existing = replay(task, kind, id, fingerprint);
        if (existing != null) {
            return existing.result();
        }
        String path = requiredText(request, "path");
        checkContent(path.getBytes(StandardCharsets.UTF_8));
        byte[] before = draft(workspace, path);
        verifyRevision(request, before);
        byte[] after = switch (kind) {
            case "write" -> bytes(requiredText(request, "content", true));
            case "modify" -> modify(before, request);
            case "delete" -> null;
            case "restore-file" -> {
                String commit = requireCommit(state, workspace, requiredText(request, "commitId"));
                yield historical(workspace, commit, path);
            }
            default -> throw error(404, "SOURCE_ACTION_NOT_FOUND");
        };
        checkContent(after);
        ObjectNode intent = json.createObjectNode().put("path", path).put("before", digest(before))
                .put("after", digest(after));
        return applyEdit(task, workspace, journal.begin(task, kind, id, fingerprint, intent, after));
    }

    private JsonNode applyEdit(UUID task, LockedWorkspace workspace, Operation operation) throws IOException {
        return applyEdit(task, workspace, operation, false);
    }

    private JsonNode applyEdit(UUID task, LockedWorkspace workspace, Operation operation, boolean settling)
            throws IOException {
        var intent = operation.intent();
        String path = requiredText(intent, "path");
        String before = optionalText(intent, "before");
        String after = optionalText(intent, "after");
        String observed = digest(draft(workspace, path));
        if (!Objects.equals(observed, before) && !Objects.equals(observed, after)) {
            blockRecovery(task, operation, path, observed);
        }
        boolean applied = Objects.equals(observed, after);
        if (settling && !applied) {
            var discarded = json.createObjectNode().put("path", path).put("revision", observed)
                    .put("changed", false).put("errorCode", "SOURCE_OPERATION_NOT_APPLIED");
            journal.finish(task, operation, discarded);
            return discarded;
        }
        if (!applied) {
            byte[] payload = operation.payload();
            if (!Objects.equals(digest(payload), after)) {
                throw new IOException("源码操作载荷不匹配");
            }
            if (after == null) {
                workspace.delete(path);
                workspace.pruneEmptyDraftParents(path);
            } else {
                checkContent(payload);
                workspace.write(path, payload);
            }
        }
        var result = json.createObjectNode().put("path", path).put("revision", after)
                .put("changed", !Objects.equals(before, after));
        journal.finish(task, operation, result);
        return result;
    }

    private void blockRecovery(UUID task, Operation operation, String path, String observed) {
        journal.block(task, GUARD_ID, json.createObjectNode().put("path", path).put("revision", observed)
                .put("operationId", operation.id().toString()).put("category", RECOVERY_CONFLICT));
        throw error(409, "SOURCE_RECOVERY_CONFLICT");
    }

    public JsonNode freeze(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, String kind, UUID id,
                           String fingerprint, String message, Ticket ticket) throws IOException {
        var op = replay(task, kind, id, fingerprint);
        if (op != null) {
            return op.result();
        }
        checkDraft(task, workspace);
        PreparedCommit prepared = workspace.prepareCommit();
        Long current = prepared.parent() == null ? null : journal.revision(state, prepared.parent());
        boolean reuse = current != null && workspace.commitTree(prepared.parent()).equals(prepared.tree());
        long revision = reuse ? current : journal.nextRevision(state);
        String fallback = message == null ? "保存本轮源码" : message;
        if (!reuse && (!kind.equals("commit") || message == null)) {
            fallback = commitMessage.suggest(workspace, prepared, fallback, fallback);
        }
        var intent = json.createObjectNode().put("parent", prepared.parent()).put("tree", prepared.tree())
                .put("revision", revision).put("message", fallback);
        return applyCommit(state, task, workspace, journal.begin(task, kind, id, fingerprint, intent, null), ticket);
    }

    private JsonNode applyCommit(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, Operation operation,
                                 Ticket ticket) throws IOException {
        checkDraft(task, workspace);
        JsonNode intent = operation.intent();
        String parent = optionalText(intent, "parent");
        String tree = requiredText(intent, "tree");
        String head = workspace.head();
        boolean replay = !Objects.equals(parent, head);
        if (replay) {
            var advanced = head == null ? null : workspace.commitInfo(head);
            if (advanced == null || !tree.equals(advanced.tree())
                    || !advanced.parents().equals(parent == null ? List.of() : List.of(parent))
                    || !advanced.message().stripTrailing().equals(requiredText(intent, "message").stripTrailing())) {
                throw error(409, "SOURCE_COMMIT_RECOVERY_CONFLICT");
            }
        } else {
            head = workspace.commit(new PreparedCommit(parent, tree), requiredText(intent, "message"),
                    operation.kind().equals("restore-commit"));
        }
        long revision = intent.path("revision").longValue();
        backup.enqueueCommittedLocked(state, revision, head, workspace, ticket);
        journal.recordRevision(state, task, revision, head);
        var result = json.createObjectNode().put("commitId", head).put("revision", revision)
                .put("changed", !Objects.equals(head, parent));
        journal.finish(task, operation, result);
        return result;
    }

    private JsonNode restore(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, UUID id,
                             JsonNode request, Ticket ticket) throws IOException {
        String fingerprint = fingerprint(request);
        var existing = replay(task, "restore", id, fingerprint);
        if (existing != null) {
            return existing.result();
        }
        String target = requireCommit(state, workspace, requiredText(request, "commitId"));
        List<String> desired = workspace.listFiles(target);
        for (String path : desired) {
            checkContent(historical(workspace, target, path));
        }
        var preserved = freeze(state, task, workspace, "restore-preserve", id, fingerprint, "恢复前保全草稿", ticket);
        var intent = json.createObjectNode().put("target", target).put("parent", preserved.path("commitId").asText());
        return applyRestore(state, task, workspace, journal.begin(task, "restore", id, fingerprint, intent, null), ticket);
    }

    private JsonNode applyRestore(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, Operation operation,
                                  Ticket ticket) throws IOException {
        String target = requiredText(operation.intent(), "target");
        String parent = requiredText(operation.intent(), "parent");
        var commit = journal.find(task, "restore-commit", operation.id());
        if (commit == null) {
            if (!parent.equals(workspace.head())) {
                throw error(409, "SOURCE_RESTORE_RECOVERY_CONFLICT");
            }
            var desired = new LinkedHashSet<>(workspace.listFiles(target));
            var original = new LinkedHashSet<>(workspace.listFiles(parent));
            var present = new LinkedHashSet<>(workspace.listDraft());
            for (String path : present) {
                if (!desired.contains(path) && !original.contains(path)) {
                    throw error(409, "SOURCE_RESTORE_RECOVERY_CONFLICT");
                }
            }
            for (String path : original) {
                if (!desired.contains(path) && present.contains(path)) {
                    restorePath(workspace, path, historical(workspace, parent, path), null);
                } else if (!desired.contains(path)
                        && present.stream().noneMatch(file -> path.startsWith(file + "/"))) {
                    workspace.pruneEmptyDraftParents(path);
                }
            }
            for (String path : desired) {
                restorePath(workspace, path, original.contains(path) ? historical(workspace, parent, path) : null,
                        historical(workspace, target, path));
            }
            checkDraft(task, workspace);
            String tree = workspace.commitTree(target);
            if (!tree.equals(workspace.prepareCommit().tree())) {
                throw error(409, "SOURCE_RESTORE_TREE_MISMATCH");
            }
            var intent = json.createObjectNode().put("parent", parent).put("tree", tree)
                    .put("revision", journal.nextRevision(state)).put("message", "恢复应用源码");
            commit = journal.begin(task, "restore-commit", operation.id(), operation.fingerprint(), intent, null);
        }
        JsonNode result = commit.result() == null ? applyCommit(state, task, workspace, commit, ticket) : commit.result();
        journal.finish(task, operation, result);
        return result;
    }

    private void restorePath(LockedWorkspace workspace, String path, byte[] before, byte[] after) throws IOException {
        byte[] actual = draft(workspace, path);
        if (Arrays.equals(actual, after)) {
            return;
        }
        if (!Arrays.equals(actual, before)) {
            throw error(409, "SOURCE_RESTORE_RECOVERY_CONFLICT");
        }
        if (after == null) {
            workspace.delete(path);
            workspace.pruneEmptyDraftParents(path);
        } else {
            checkContent(after);
            workspace.write(path, after);
        }
    }

    public void recover(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, Ticket ticket) throws IOException {
        recover(state, task, workspace, ticket, false);
    }

    private void recover(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, Ticket ticket,
                         boolean settling) throws IOException {
        requireUnblocked(task);
        for (Operation operation : journal.pending(task)) {
            if (operation.result() != null || journal.find(task, operation.kind(), operation.id()).result() != null) {
                continue;
            }
            switch (operation.kind()) {
                case "write", "modify", "delete", "restore-file", "lockfile", "repair" ->
                        applyEdit(task, workspace, operation, settling);
                case "commit", "freeze", "settlement", "restore-preserve", "restore-commit",
                        "build-freeze", "lockfile-freeze" ->
                        applyCommit(state, task, workspace, operation, ticket);
                case "restore" -> {
                    if (settling) {
                        reconcileRestore(state, task, workspace, operation, ticket);
                    } else {
                        applyRestore(state, task, workspace, operation, ticket);
                    }
                }
                default -> throw error(409, "SOURCE_RECOVERY_CONFLICT");
            }
        }
    }

    private void reconcileRestore(SourceWorkspaceState state, UUID task, LockedWorkspace workspace,
                                  Operation operation, Ticket ticket) throws IOException {
        var commit = journal.find(task, "restore-commit", operation.id());
        if (commit != null) {
            // 已进入提交阶段，文件树必须与当时核对的结果一致，只补齐提交及日志。
            if (!workspace.prepareCommit().tree().equals(requiredText(commit.intent(), "tree"))) {
                throw error(409, "SOURCE_RESTORE_TREE_MISMATCH");
            }
            journal.finish(task, operation, commit.result() == null
                    ? applyCommit(state, task, workspace, commit, ticket) : commit.result());
            return;
        }
        String parent = requiredText(operation.intent(), "parent");
        String target = requiredText(operation.intent(), "target");
        if (!parent.equals(workspace.head())) {
            throw error(409, "SOURCE_RESTORE_RECOVERY_CONFLICT");
        }
        var present = new LinkedHashSet<>(workspace.listDraft());
        var original = new LinkedHashSet<>(workspace.listFiles(parent));
        var desired = new LinkedHashSet<>(workspace.listFiles(target));
        var paths = new LinkedHashSet<>(present);
        paths.addAll(original);
        paths.addAll(desired);
        // 只读每棵树实际存在的文件；同一路径在另一棵树里可能是目录。
        for (String path : paths) {
            byte[] observed = present.contains(path) ? draft(workspace, path) : null;
            byte[] before = original.contains(path) ? historical(workspace, parent, path) : null;
            byte[] after = desired.contains(path) ? historical(workspace, target, path) : null;
            if (!Arrays.equals(observed, before) && !Arrays.equals(observed, after)) {
                blockRecovery(task, operation, path, digest(observed));
            }
        }
        journal.finish(task, operation, json.createObjectNode().put("errorCode", "SOURCE_RESTORE_INTERRUPTED")
                .put("changed", !workspace.prepareCommit().tree().equals(workspace.commitTree(parent))));
    }

    public String settle(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, boolean chatOnly,
                         String outcome, Ticket ticket) throws IOException {
        recover(state, task, workspace, ticket, true);
        if ((chatOnly && !journal.changed(task)) || (workspace.head() == null && workspace.listDraft().isEmpty())) {
            return workspace.head();
        }
        return freeze(state, task, workspace, "settlement", SETTLEMENT_ID, fingerprint(task),
                switch (outcome) {
                    case "cancelled" -> "保存停止生成时的草稿";
                    case "failed" -> "保存生成失败时的草稿";
                    default -> "保存本轮生成的源码";
                }, ticket).path("commitId").asText();
    }

    JsonNode writeLockfile(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, UUID operation,
                           byte[] bytes) throws IOException {
        var request = json.createObjectNode().put("path", "package-lock.json").put("content", text(bytes));
        String fingerprint = fingerprint(request);
        var prior = replay(task, "lockfile", operation, fingerprint);
        if (prior != null) {
            return prior.result();
        }
        byte[] before = draft(workspace, "package-lock.json");
        checkContent(bytes);
        var intent = json.createObjectNode().put("path", "package-lock.json").put("before", digest(before))
                .put("after", digest(bytes));
        return applyEdit(task, workspace, journal.begin(task, "lockfile", operation, fingerprint, intent, bytes));
    }

    public boolean taskChanged(UUID task) {
        return journal.changed(task);
    }

    private void checkDraft(UUID task, LockedWorkspace workspace) throws IOException {
        var violation = guard.checkDraft(workspace);
        if (violation.isPresent()) {
            var rejected = violation.get();
            String revision = digest(draft(workspace, rejected.path()));
            journal.block(task, GUARD_ID, json.createObjectNode().put("path", rejected.path())
                    .put("revision", revision).put("category", rejected.category().name()));
            throw error(409, "SOURCE_BLOCKED_" + rejected.category().name());
        }
    }

    private void requireUnblocked(UUID task) {
        var blocked = journal.find(task, "guard", GUARD_ID);
        if (blocked != null && blocked.result() == null) {
            throw error(409, "SOURCE_BLOCKED_" + blocked.intent().path("category").asText());
        }
    }

    String requireCommit(SourceWorkspaceState state, LockedWorkspace workspace, String commit) throws IOException {
        if (!commit.matches("[0-9a-f]{40}") || journal.revision(state, commit) == null
                || !workspace.containsCommit(commit)) {
            throw error(404, "SOURCE_COMMIT_NOT_FOUND");
        }
        return commit;
    }

    private Operation replay(UUID task, String kind, UUID id, String fingerprint) {
        var existing = journal.find(task, kind, id);
        if (existing != null && !existing.fingerprint().equals(fingerprint)) {
            throw error(409, "OPERATION_ID_REUSED");
        }
        return existing;
    }

    private byte[] historical(LockedWorkspace workspace, String commit, String path) throws IOException {
        try {
            return workspace.readCommit(commit, path, MAX_SOURCE_BYTES);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private byte[] draft(LockedWorkspace workspace, String path) throws IOException {
        try {
            return workspace.read(path, MAX_SOURCE_BYTES);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private static void verifyRevision(JsonNode request, byte[] before) {
        if (request.has("expectedRevision")
                && !Objects.equals(optionalText(request, "expectedRevision"), digest(before))) {
            throw error(409, "SOURCE_REVISION_CHANGED");
        }
    }

    private static byte[] modify(byte[] before, JsonNode request) {
        if (before == null) {
            throw error(404, "SOURCE_FILE_NOT_FOUND");
        }
        String oldText = requiredText(request, "oldText");
        String newText = requiredText(request, "newText", true);
        String current = text(before);
        int matches = 0;
        for (int offset = 0; (offset = current.indexOf(oldText, offset)) != -1; offset += oldText.length()) {
            matches++;
        }
        if (matches == 0) {
            throw error(409, "SOURCE_MATCH_NOT_FOUND");
        }
        if (current.length() + (long) matches * (newText.length() - oldText.length()) > MAX_SOURCE_BYTES) {
            throw error(413, "SOURCE_FILE_TOO_LARGE");
        }
        return bytes(current.replace(oldText, newText));
    }

    private String commitMessage(JsonNode request) {
        String message = optionalText(request, "message");
        if (message == null || message.isBlank()) {
            return null;
        }
        checkContent(bytes(message));
        if (message.length() > 1000 || message.indexOf(0) >= 0) {
            throw error(400, "INVALID_COMMIT_MESSAGE");
        }
        return message;
    }

    void checkContent(byte[] bytes) {
        if (bytes != null) {
            guard.check(bytes).ifPresent(category -> {
                throw error(422, "SOURCE_REJECTED_" + category.name());
            });
        }
    }

    static String requiredText(JsonNode request, String field) {
        return requiredText(request, field, false);
    }

    private static String requiredText(JsonNode request, String field, boolean emptyAllowed) {
        String value = optionalText(request, field);
        if (value == null || (!emptyAllowed && value.isBlank())) {
            throw error(400, "INVALID_SOURCE_REQUEST");
        }
        return value;
    }

    static String optionalText(JsonNode request, String field) {
        JsonNode value = request.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw error(400, "INVALID_SOURCE_REQUEST");
        }
        return value.textValue();
    }

    static UUID operationId(JsonNode request) {
        return uuid(request, "operationId");
    }

    static UUID uuid(JsonNode request, String field) {
        try {
            String value = requiredText(request, field);
            UUID id = UUID.fromString(value);
            if (id.toString().equals(value)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // 同一调用标识仅接受标准 UUID 表示。
        }
        throw error(400, "INVALID_SOURCE_REQUEST");
    }

    private static byte[] bytes(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (!text(bytes).equals(text)) {
            throw error(400, "INVALID_SOURCE_ENCODING");
        }
        if (bytes.length > MAX_SOURCE_BYTES) {
            throw error(413, "SOURCE_FILE_TOO_LARGE");
        }
        return bytes;
    }

    private static String text(byte[] value) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(value)).toString();
        } catch (CharacterCodingException error) {
            throw error(422, "SOURCE_FILE_NOT_UTF8");
        }
    }

    static String digest(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("缺少 SHA-256", error);
        }
    }

    static String fingerprint(Object request) {
        if (request instanceof JsonNode node && node.isObject()) {
            var fields = new java.util.TreeMap<String, JsonNode>();
            node.fields().forEachRemaining(entry -> fields.put(entry.getKey(), entry.getValue()));
            var sorted = new ArrayList<String>();
            fields.forEach((key, value) -> sorted.add(key + ":" + value));
            return digest(String.join("\n", sorted).getBytes(StandardCharsets.UTF_8));
        }
        return digest(request.toString().getBytes(StandardCharsets.UTF_8));
    }

    static SourceOperationException error(int status, String code) {
        return new SourceOperationException(status, code);
    }
}

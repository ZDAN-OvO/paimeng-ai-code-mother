package com.zdan.paimengaicodemother.source.generation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zdan.paimengaicodemother.agent.PythonAgentClient;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.SourceBuildRequest;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.source.generation.VersionedArtifactReceiver.BuildArtifact;
import com.zdan.paimengaicodemother.source.generation.VersionedArtifactReceiver.Receipt;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import static com.zdan.paimengaicodemother.source.generation.VersionedSources.*;

@Service
public class VersionedBuilds {
    private static final int MAX_PACKAGE_BYTES = 4 * 1024 * 1024;
    private static final String SELECT = """
            SELECT b.build_id,b.task_id,b.operation_id,b.phase,b.history,b.commit_id,b.revision,
                   b.input_hash,b.lockfile_hash,b.fingerprint,b.execution_token_hash,b.status,b.result,b.receipt
            FROM generation_source_build b
            """;
    private final SourceGenerationJournal journal;
    private final SourceBuildFiles files;
    private final VersionedSources sources;
    private final ObjectProvider<VersionedArtifactReceiver> receiver;
    private final PythonAgentClient agent;
    private final ObjectMapper json;

    VersionedBuilds(SourceGenerationJournal journal, SourceBuildFiles files, VersionedSources sources,
                    ObjectProvider<VersionedArtifactReceiver> receiver, PythonAgentClient agent, ObjectMapper json) {
        this.journal = journal;
        this.files = files;
        this.sources = sources;
        this.receiver = receiver;
        this.agent = agent;
        this.json = json;
    }

    public Response start(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, String type,
                          String token, JsonNode request, Ticket ticket) throws IOException {
        sources.recover(state, task, workspace, ticket);
        UUID operation = operationId(request);
        String fingerprint = fingerprint(request);
        Build existing = forPhase(task, operation, "build");
        if (existing != null) {
            if (!existing.fingerprint().equals(fingerprint)) {
                throw error(409, "OPERATION_ID_REUSED");
            }
            return progress(state, workspace, type, token, existing, ticket);
        }
        boolean history = request.path("history").asBoolean();
        String commit = optionalText(request, "commitId");
        if (!history && commit == null) {
            commit = sources.freeze(state, task, workspace, "build-freeze", operation, fingerprint,
                    "保存待构建源码", ticket).path("commitId").asText();
        }
        commit = sources.requireCommit(state, workspace, commit == null ? "" : commit);
        if (!history && (!commit.equals(workspace.head()) || !workspace.isClean())) {
            throw error(409, "BUILD_SOURCE_CHANGED");
        }
        if (history) {
            scanCommit(workspace, commit);
        }
        long revision = journal.revision(state, commit);
        boolean vue = type.equals("vue_project");
        byte[] lockfile = vue ? readLockfile(workspace, commit) : null;
        boolean lockValid = !vue || lockfile != null && validLockfile(workspace, commit, lockfile);
        JsonNode environment = history && !request.path("currentEnvironment").asBoolean()
                ? previousEnvironment(state, commit) : null;
        var input = json.createObjectNode();
        input.set("environment", environment);
        input.put("prepareRequired", !lockValid && !history);
        Build build = insert(state, task, operation, "build", history, commit, revision, digest(lockfile),
                fingerprint, token, input);
        if (!lockValid && history) {
            update(build, "failed", input.put("errorCode", "INCOMPATIBLE_LOCKFILE"), null);
            return new Response(result(find(task, build.id())), null);
        }
        return progress(state, workspace, type, token, build, ticket);
    }

    public Response status(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, String type,
                           String token, JsonNode request, Ticket ticket) throws IOException {
        Build build = requireBuild(task, uuid(request, "buildId"));
        if (!build.phase().equals("build")) {
            throw error(404, "BUILD_NOT_FOUND");
        }
        return progress(state, workspace, type, token, build, ticket);
    }

    public JsonNode operation(UUID task, JsonNode request) {
        Build build = forPhase(task, operationId(request), "build");
        if (build == null) {
            throw error(404, "OPERATION_NOT_FOUND");
        }
        return json.createObjectNode().put("status", "succeeded").set("result", result(build));
    }

    private Response progress(SourceWorkspaceState state, LockedWorkspace workspace, String type, String token,
                              Build build, Ticket ticket) throws IOException {
        verifyToken(build, token);
        if (!List.of("preparing", "running").contains(build.status())) {
            return new Response(result(build), null);
        }
        if (build.result().path("prepareRequired").asBoolean()) {
            Build preparation = forPhase(build.task(), build.operation(), "prepare");
            if (preparation == null) {
                preparation = insert(state, build.task(), build.operation(), "prepare", false, build.commit(),
                        build.revision(), build.lockHash(), build.fingerprint(), token, json.createObjectNode());
            }
            if (preparation.status().equals("succeeded")) {
                prepareFormal(state, workspace, build, preparation, ticket);
                build = requireBuild(build.task(), build.id());
                if (build.status().equals("failed")) {
                    return new Response(result(build), null);
                }
            } else if (preparation.status().equals("failed") || preparation.status().equals("cancelled")) {
                update(build, preparation.status(), preparation.result(), null);
                return new Response(result(requireBuild(build.task(), build.id())), null);
            } else {
                return new Response(result(build), launch(state, workspace, type, token, preparation));
            }
        }
        return new Response(result(build), launch(state, workspace, type, token, build));
    }

    private void prepareFormal(SourceWorkspaceState state, LockedWorkspace workspace, Build formal, Build preparation,
                               Ticket ticket) throws IOException {
        byte[] lockfile = files.readLockfile(preparation.id());
        if (!Objects.equals(digest(lockfile), preparation.result().path("outputHash").textValue())) {
            throw error(409, "BUILD_OUTPUT_CHANGED");
        }
        var write = journal.find(formal.task(), "lockfile", formal.operation());
        if (write == null && (!preparation.commit().equals(workspace.head()) || !workspace.isClean())) {
            update(formal, "failed", json.createObjectNode().put("errorCode", "BUILD_SOURCE_CHANGED"), null);
            return;
        }
        sources.recover(state, formal.task(), workspace, ticket);
        sources.writeLockfile(state, formal.task(), workspace, formal.operation(), lockfile);
        JsonNode frozen = sources.freeze(state, formal.task(), workspace, "lockfile-freeze", formal.operation(),
                digest(lockfile), "保存构建依赖锁文件", ticket);
        String commit = frozen.path("commitId").asText();
        long revision = frozen.path("revision").longValue();
        var input = json.createObjectNode();
        input.set("environment", preparation.result().get("environment"));
        String inputHash = inputHash(state, "build", commit, digest(lockfile), input.get("environment"));
        journal.update("""
                UPDATE generation_source_build SET commit_id=?,revision=?,lockfile_hash=?,input_hash=?,
                    result=CAST(? AS jsonb)
                WHERE build_id=? AND status='preparing'
                """, commit, revision, digest(lockfile), inputHash, journal.encode(input), formal.id());
    }

    private SourceBuildRequest launch(SourceWorkspaceState state, LockedWorkspace workspace,
                                      String type, String token, Build build) throws IOException {
        verifyToken(build, token);
        if (build.status().equals("preparing")) {
            scanCommit(workspace, build.commit());
            files.export(workspace, build.commit(), build.id());
            update(build, "running", build.result(), null);
        }
        JsonNode environment = build.result().get("environment");
        return new SourceBuildRequest(Long.toString(state.appId()), build.task(), build.id(), build.commit(), type,
                build.phase(), build.id(), token, state.generation(), build.inputHash(), build.lockHash(),
                environment == null || environment.isNull() ? null : environment);
    }

    public JsonNode accept(SourceWorkspaceState state, UUID task, LockedWorkspace workspace, String type, String token,
                           JsonNode request, MaterialPublisher materials, Ticket ticket) throws IOException {
        Build build = requireBuild(task, uuid(request, "buildId"));
        verifyToken(build, token);
        if (!build.commit().equals(requiredText(request, "commitId"))
                || !build.inputHash().equals(requiredText(request, "inputHash"))) {
            throw error(409, "BUILD_INPUT_MISMATCH");
        }
        String status = requiredText(request, "status");
        if (!List.of("succeeded", "failed", "cancelled").contains(status)) {
            throw error(400, "INVALID_BUILD_STATUS");
        }
        String callback = fingerprint(request);
        if (!build.status().equals("running")) {
            if (build.result() == null || !callback.equals(build.result().path("callback").asText())) {
                throw error(409, "BUILD_RESULT_CONFLICT");
            }
            if (build.status().equals("received") && build.history()) {
                markReady(state, build, materials, ticket);
            }
            return json.createObjectNode();
        }
        var result = json.createObjectNode().put("callback", callback);
        if (!status.equals("succeeded")) {
            String code = optionalText(request, "errorCode");
            result.put("errorCode", code != null && code.matches("[A-Z0-9_-]{1,64}") ? code : "BUILD_FAILED");
            if (validEnvironment(type, request.get("environment"))) {
                result.set("environment", request.get("environment"));
            }
            update(build, status, result, null);
            return json.createObjectNode();
        }
        JsonNode environment = request.get("environment");
        if (!validEnvironment(type, environment)) {
            update(build, "failed", result.put("errorCode", "INVALID_BUILD_ENVIRONMENT"), null);
            return json.createObjectNode();
        }
        JsonNode requested = build.result().get("environment");
        if (requested != null && !requested.isNull() && !requested.equals(environment)) {
            update(build, "failed", result.put("errorCode", "BUILD_ENVIRONMENT_MISMATCH"), null);
            return json.createObjectNode();
        }
        result.set("environment", environment);
        Path candidate;
        try {
            if (build.phase().equals("prepare")) {
                byte[] lockfile = files.readLockfile(build.id());
                sources.checkContent(lockfile);
                if (!validLockfile(workspace, build.commit(), lockfile)) {
                    update(build, "failed", result.put("errorCode", "INVALID_LOCKFILE_OUTPUT"), null);
                } else {
                    update(build, "succeeded", result.put("outputHash", digest(lockfile)), null);
                }
                return json.createObjectNode();
            }
            candidate = files.accept(build.id(), sources);
        } catch (SourceOperationException rejected) {
            if (rejected.status() != 422) {
                throw rejected;
            }
            update(build, "failed", result.put("errorCode", rejected.code()), null);
            return json.createObjectNode();
        } catch (NoSuchFileException missing) {
            update(build, "failed", result.put("errorCode", "BUILD_OUTPUT_MISSING"), null);
            return json.createObjectNode();
        }
        BuildArtifact artifact = artifact(state, build, result, candidate);
        Receipt receipt = requireReceiver().receive(artifact, ticket);
        if (receipt == null || receipt.artifactId() == null || receipt.previewUrl() == null) {
            throw new IOException("产物接收没有返回有效收据");
        }
        update(build, "received", result, json.valueToTree(receipt));
        if (build.history()) {
            markReady(state, requireBuild(task, build.id()), materials, ticket);
        }
        return json.createObjectNode();
    }

    public JsonNode validatedCurrent(UUID task, UUID buildId, String commit) {
        if (buildId == null || commit == null) {
            return null;
        }
        Build build = find(task, buildId);
        if (build == null || build.history() || !build.phase().equals("build") || !commit.equals(build.commit())
                || !List.of("received", "succeeded").contains(build.status())) {
            return null;
        }
        return result(build);
    }

    public String finish(SourceWorkspaceState state, UUID task, UUID chosenBuild,
                         MaterialPublisher materials, Ticket ticket) throws IOException {
        Build current = null;
        for (Build build : query("WHERE b.task_id=? AND b.status IN ('preparing','running','received')", task)) {
            if (build.id().equals(chosenBuild) && build.status().equals("received") && !build.history()) {
                current = build;
            } else if (build.history() && build.status().equals("received")) {
                markReady(state, build, materials, ticket);
            } else {
                cancel(build);
            }
        }
        return current == null ? null : markReady(state, current, materials, ticket);
    }

    public void stopUnsettled(UUID task) {
        for (Build build : query("WHERE b.task_id=? AND b.status IN ('preparing','running','received')", task)) {
            cancel(build);
        }
    }

    private void cancel(Build build) {
        boolean stopped = build.status().equals("preparing");
        if (build.status().equals("running")) {
            confirmPythonStopped(build.id());
            stopped = true;
        }
        var result = json.createObjectNode().put("errorCode", "BUILD_CANCELLED").put("pythonStopped", stopped);
        update(build, "cancelled", result, build.receipt());
    }

    private void confirmPythonStopped(UUID build) {
        if (agent.cancelSourceBuild(build) != PythonAgentClient.CancelStatus.STOPPED) {
            throw error(503, "BUILD_CANCELLATION_PENDING");
        }
    }

    public JsonNode historyPreview(UUID task, UUID buildId) {
        return historyPreview(task, "AND b.build_id=?", buildId);
    }

    public JsonNode latestHistoryPreview(UUID task) {
        return historyPreview(task, "");
    }

    private JsonNode historyPreview(UUID task, String filter, Object... args) {
        var parameters = new java.util.ArrayList<Object>();
        parameters.add(task);
        parameters.addAll(List.of(args));
        return journal.query("""
                SELECT b.build_id,b.commit_id,a.artifact_id,b.receipt->>'previewUrl',a.expires_at
                FROM generation_source_build b
                JOIN generation_task t ON t.task_id=b.task_id
                JOIN app_source_artifact a ON a.artifact_id=(b.receipt->>'artifactId')::uuid
                    AND a.app_id=t.app_id AND a.repository_id=t.source_repository_id AND a.commit_id=b.commit_id
                WHERE b.task_id=? AND b.history AND b.status='succeeded'
                    AND a.history AND a.ready AND NOT a.retired AND NOT a.invalidated
                    AND a.expires_at > clock_timestamp()
                """ + filter + " ORDER BY b.created_at DESC LIMIT 1",
                (row, index) -> (JsonNode) json.createObjectNode().put("buildId", row.getString(1))
                        .put("commitId", row.getString(2)).put("artifactId", row.getString(3))
                        .put("previewUrl", row.getString(4))
                        .put("expiresAt", row.getObject(5, java.time.OffsetDateTime.class).toInstant().toString()),
                parameters.toArray()).stream().findFirst().orElse(null);
    }

    public JsonNode latestContext(SourceWorkspaceState state) {
        return query("""
                JOIN generation_task t ON t.task_id=b.task_id
                WHERE t.app_id=? AND t.source_repository_id=? AND NOT b.history AND b.phase='build'
                ORDER BY b.created_at DESC LIMIT 1
                """, state.appId(), state.repositoryId()).stream().findFirst().map(this::result).orElse(null);
    }

    public void clean(UUID task) throws IOException {
        for (Build build : query("WHERE b.task_id=?", task)) {
            if (List.of("preparing", "running", "received").contains(build.status())) {
                throw error(503, "BUILD_CLEANUP_PENDING");
            }
            // 回调提交后 Python 还可能持有 work 的执行锁并写回确认。
            if (!build.result().path("pythonStopped").asBoolean() && files.hasWorkDirectory(build.id())) {
                confirmPythonStopped(build.id());
            }
            files.clean(build.id());
        }
    }

    private String markReady(SourceWorkspaceState state, Build build, MaterialPublisher materials, Ticket ticket)
            throws IOException {
        Receipt receipt = json.convertValue(build.receipt(), Receipt.class);
        Path candidate = files.candidate(build.id());
        try {
            materials.publish(candidate, build.history());
        } catch (MaterialRejected rejected) {
            var result = ((ObjectNode) build.result()).deepCopy().put("errorCode", rejected.getMessage());
            update(build, "failed", result, build.receipt());
            return rejected.getMessage();
        }
        requireReceiver().markReady(artifact(state, build, build.result(), candidate), receipt, ticket);
        update(build, "succeeded", build.result(), build.receipt());
        return null;
    }

    private BuildArtifact artifact(SourceWorkspaceState state, Build build, JsonNode result, Path candidate) {
        return new BuildArtifact(state.appId(), build.task(), build.id(), build.commit(), build.revision(),
                build.inputHash(), build.lockHash(), result.get("environment"), build.history(), candidate);
    }

    private VersionedArtifactReceiver requireReceiver() {
        var service = receiver.getIfAvailable();
        if (service == null) {
            throw error(503, "SOURCE_ARTIFACT_RECEIVER_UNAVAILABLE");
        }
        return service;
    }

    private void scanCommit(LockedWorkspace workspace, String commit) throws IOException {
        for (String file : workspace.listFiles(commit)) {
            sources.checkContent(workspace.readCommit(commit, file, MAX_PACKAGE_BYTES));
        }
    }

    private byte[] readLockfile(LockedWorkspace workspace, String commit) throws IOException {
        try {
            return workspace.readCommit(commit, "package-lock.json", MAX_PACKAGE_BYTES);
        } catch (NoSuchFileException missing) {
            return null;
        }
    }

    private boolean validLockfile(LockedWorkspace workspace, String commit, byte[] bytes) throws IOException {
        JsonNode packageJson;
        JsonNode lockfile;
        try {
            packageJson = json.readTree(workspace.readCommit(commit, "package.json", MAX_PACKAGE_BYTES));
            lockfile = json.readTree(bytes);
        } catch (com.fasterxml.jackson.core.JsonProcessingException | NoSuchFileException invalid) {
            return false;
        }
        if (packageJson == null || !packageJson.isObject() || lockfile == null
                || !lockfile.path("lockfileVersion").isIntegralNumber() || lockfile.path("lockfileVersion").asInt() < 2
                || !lockfile.path("packages").path("").isObject()) {
            return false;
        }
        JsonNode root = lockfile.path("packages").path("");
        for (String field : List.of("name", "version", "dependencies", "devDependencies",
                "optionalDependencies", "peerDependencies", "workspaces")) {
            JsonNode expected = packageJson.get(field);
            JsonNode actual = root.get(field);
            if (expected != null && expected.isEmpty() && expected.isContainerNode() && actual == null) {
                continue;
            }
            if (!Objects.equals(expected, actual)) {
                return false;
            }
        }
        return true;
    }

    private static boolean validEnvironment(String type, JsonNode environment) {
        if (environment == null || !environment.isObject() || environment.size() != 1) {
            return false;
        }
        if (type.equals("vue_project")) {
            return environment.path("nodeImage").asText().matches("[A-Za-z0-9._:/-]+@sha256:[0-9a-f]{64}");
        }
        return environment.path("staticValidatorVersion").asText().matches("[0-9]{1,8}");
    }

    private JsonNode previousEnvironment(SourceWorkspaceState state, String commit) {
        return query("""
                JOIN generation_task t ON t.task_id=b.task_id
                WHERE t.app_id=? AND t.source_repository_id=? AND b.commit_id=? AND b.status='succeeded'
                    AND b.phase='build' ORDER BY b.created_at DESC LIMIT 1
                """, state.appId(), state.repositoryId(), commit).stream().findFirst()
                .map(build -> build.result().get("environment")).orElse(null);
    }

    private Build insert(SourceWorkspaceState state, UUID task, UUID operation, String phase, boolean history,
                         String commit, long revision, String lockHash, String fingerprint,
                         String token, JsonNode data) {
        UUID id = UUID.randomUUID();
        String inputHash = inputHash(state, phase, commit, lockHash, data.get("environment"));
        journal.update("""
                INSERT INTO generation_source_build
                    (build_id,task_id,operation_id,phase,history,commit_id,revision,input_hash,
                     lockfile_hash,fingerprint,execution_token_hash,status,result)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,'preparing',CAST(? AS jsonb))
                """, id, task, operation, phase, history, commit, revision, inputHash, lockHash, fingerprint,
                digest(token.getBytes(StandardCharsets.UTF_8)), journal.encode(data));
        return requireBuild(task, id);
    }

    private String inputHash(SourceWorkspaceState state, String phase, String commit, String lockHash, JsonNode env) {
        return fingerprint(json.createObjectNode().put("repositoryId", state.repositoryId().toString())
                .put("workspaceGeneration", state.generation()).put("phase", phase)
                .put("commitId", commit).put("lockfileSha256", lockHash).set("environment", env));
    }

    private void update(Build build, String status, JsonNode result, JsonNode receipt) {
        if (journal.update("""
                UPDATE generation_source_build SET status=?,result=CAST(? AS jsonb),receipt=CAST(? AS jsonb)
                WHERE build_id=? AND status=?
                """, status, journal.encode(result), journal.encode(receipt), build.id(), build.status()) != 1) {
            throw new IllegalStateException("构建登记状态不一致");
        }
    }

    private List<Build> query(String tail, Object... parameters) {
        RowMapper<Build> row = (result, index) -> new Build(result.getObject(1, UUID.class),
                result.getObject(2, UUID.class), result.getObject(3, UUID.class), result.getString(4),
                result.getBoolean(5), result.getString(6), result.getLong(7), result.getString(8),
                result.getString(9), result.getString(10), result.getString(11), result.getString(12),
                journal.parse(result.getString(13)), journal.parse(result.getString(14)));
        return journal.query(SELECT + tail, row, parameters);
    }

    private Build forPhase(UUID task, UUID operation, String phase) {
        return query("WHERE b.task_id=? AND b.operation_id=? AND b.phase=?", task, operation, phase)
                .stream().findFirst().orElse(null);
    }

    private Build find(UUID task, UUID id) {
        return query("WHERE b.task_id=? AND b.build_id=?", task, id).stream().findFirst().orElse(null);
    }

    private Build requireBuild(UUID task, UUID id) {
        Build found = find(task, id);
        if (found == null) {
            throw error(404, "BUILD_NOT_FOUND");
        }
        return found;
    }

    private static void verifyToken(Build build, String token) {
        byte[] expected = build.tokenHash().getBytes(StandardCharsets.US_ASCII);
        byte[] actual = digest(token.getBytes(StandardCharsets.UTF_8)).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(expected, actual)) {
            throw error(403, "BUILD_EXECUTION_EXPIRED");
        }
    }

    private ObjectNode result(Build build) {
        // 当前产物先接收，生成终态负责使它对外可见。
        String status = build.status().equals("received") && !build.history() ? "succeeded" : build.status();
        var result = json.createObjectNode().put("buildId", build.id().toString()).put("commitId", build.commit())
                .put("revision", build.revision()).put("status", status).put("inputHash", build.inputHash())
                .put("lockfileSha256", build.lockHash());
        if (build.result() != null) {
            if (build.result().hasNonNull("environment")) {
                result.set("environment", build.result().get("environment"));
            }
            if (build.result().hasNonNull("errorCode")) {
                result.set("errorCode", build.result().get("errorCode"));
            }
        }
        if (build.receipt() != null && build.status().equals("succeeded")) {
            result.set("artifactId", build.receipt().get("artifactId"));
            result.set("previewUrl", build.receipt().get("previewUrl"));
        }
        return result;
    }

    public record Response(JsonNode result, SourceBuildRequest launch) {
    }

    @FunctionalInterface
    public interface MaterialPublisher {
        void publish(Path releaseRoot, boolean history) throws IOException;
    }

    public static final class MaterialRejected extends RuntimeException {
        public MaterialRejected(String code) {
            super(code);
        }
    }

    private record Build(UUID id, UUID task, UUID operation, String phase, boolean history, String commit,
                         long revision, String inputHash, String lockHash, String fingerprint, String tokenHash,
                         String status, JsonNode result, JsonNode receipt) {
    }
}

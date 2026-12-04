package com.zdan.paimengaicodemother.source.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.source.ReleaseVolume;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.backup.SourceBackupQueue;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static com.zdan.paimengaicodemother.source.migration.LegacySourceFiles.require;
import static com.zdan.paimengaicodemother.source.migration.LegacySourceFiles.sha256;

/** 不装配 HTTP、业务调度或远端备份客户端。只在专用 PostgreSQL 会话内推进迁移。 */
final class LegacySourceMigration {
    static final long LOCK_KEY = 7066246869257125L;
    private static final Set<String> TYPES = Set.of("html", "multi_file", "vue_project");
    private static final Delivery NONE = new Delivery(null, null, null);
    private final DataSource db;
    private final WorkspaceProperties paths;
    private final WriteBarrier barrier;
    private final ObjectMapper json;
    private final LegacySourceFiles files;
    private final SourceWorkspace volume;
    private final ReleaseVolume releases;
    private final MigrationCheckpoint checkpoint;

    LegacySourceMigration(DataSource db, WorkspaceProperties paths, WriteBarrier barrier, ObjectMapper json,
                          SourceContentGuard guard, MigrationCheckpoint checkpoint) {
        this.db = db;
        this.paths = paths;
        this.barrier = barrier;
        this.json = json;
        this.files = new LegacySourceFiles(guard, json);
        this.volume = new SourceWorkspace(paths.getSourceRootDir());
        this.releases = new ReleaseVolume(paths);
        this.checkpoint = checkpoint;
        checkDistinctRoots(List.of(paths.getCodeOutputRootDir(), paths.getCodeDeployRootDir(),
                paths.getCodeStagingRootDir(), paths.getSourceRootDir()));
    }

    Inventory inventory() throws SQLException, IOException {
        try (var connection = db.getConnection()) {
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            return transaction(connection, () -> inventory(session(connection)));
        }
    }

    Result apply(String epoch, Inventory expected, Path evidenceRoot, List<String> schema)
            throws SQLException, IOException {
        require(epoch != null && !epoch.isBlank(), "迁移批次不能为空");
        require(expected != null && expected.version() == 1 && expected.apps() != null, "盘点格式无效");
        require(schema.size() == 2, "离线迁移必须执行 SQL 14、15");
        checkDistinctRoots(List.of(paths.getCodeOutputRootDir(), paths.getCodeDeployRootDir(),
                paths.getCodeStagingRootDir(), paths.getSourceRootDir(), evidenceRoot));
        try (var connection = db.getConnection()) {
            var session = session(connection);
            require(yes(session, "SELECT pg_try_advisory_lock(?)", LOCK_KEY), "已有迁移或放行进程持有 PostgreSQL 专用锁");
            try {
                checkBatch(session, epoch);
                verifyInventory(session, expected);
                for (var entry : expected.apps()) {
                    if (entry.kind() == Kind.LEGACY && "vue_project".equals(entry.codeGenType())
                            && !entry.sourceFiles().isEmpty()) {
                        files.verifiedVue(evidenceRoot, entry.appId(), new LegacySourceFiles.Tree(entry.sourceFiles(), Map.of()));
                    }
                }
                transaction(connection, () -> {
                    session.execute("SET LOCAL lock_timeout = '5s'");
                    for (String statements : schema) {
                        checkBatch(session, epoch);
                        try (var ddl = connection.createStatement()) {
                            ddl.execute(statements);
                        }
                    }
                    checkBatch(session, epoch);
                    return null;
                });
                int migrated = 0;
                int versioned = 0;
                int deleted = 0;
                for (var entry : expected.apps()) {
                    checkBatch(session, epoch);
                    switch (entry.kind()) {
                        case LEGACY -> {
                            withApplication(connection, session, entry.appId(), () -> {
                                migrate(connection, session, epoch, entry, evidenceRoot);
                                return null;
                            });
                            migrated++;
                        }
                        case VERSIONED -> versioned++;
                        case DELETED -> {
                            if (entry.delivery().deployKey() != null) {
                                withApplication(connection, session, entry.appId(), () -> {
                                    checkBatch(session, epoch);
                                    var checked = inspect(session, requireApp(session, entry.appId()), false).entry();
                                    require(entry.equals(checked), "删除应用的遗留发布与盘点不一致");
                                    checkBatch(session, epoch);
                                    releases.disable(entry.delivery().deployKey());
                                    return null;
                                });
                            }
                            deleted++;
                        }
                    }
                }
                verifyInventory(session, expected);
                checkBatch(session, epoch);
                require(!yes(session, """
                        SELECT EXISTS (SELECT 1 FROM public.app WHERE NOT source_versioned AND "isDelete" = 0)
                        OR EXISTS (SELECT 1 FROM public.app_source_migration WHERE completed_at IS NULL)
                        """), "存在未迁入应用或未完成意图");
                return new Result(expected.apps().size(), migrated, versioned, deleted);
            } finally {
                unlock(connection, session, "SELECT pg_advisory_unlock(?)", LOCK_KEY);
            }
        }
    }

    private void migrate(Connection connection, JdbcTemplate session, String epoch, Entry entry, Path evidenceRoot)
            throws SQLException, IOException {
        checkBatch(session, epoch);
        volume.withLock(Long.toString(entry.appId()), locked -> {
            checkBatch(session, epoch);
            var checked = inspect(session, requireApp(session, entry.appId()), true);
            require(entry.equals(checked.entry()), "持卷锁核对的旧应用与盘点不一致：" + entry.appId());
            var source = checked.tree();
            var input = entry.codeGenType().equals("vue_project") && !source.hashes().isEmpty()
                    ? files.verifiedVue(evidenceRoot, entry.appId(), source)
                    : new LegacySourceFiles.Input(source.hashes(), source.contents(), null);
            String originalFingerprint = fingerprint(source.hashes());
            String inputFingerprint = fingerprint(input.hashes());
            String inventoryFingerprint = fingerprint(List.of(entry, Objects.toString(input.evidenceFingerprint(), "")));
            var intent = loadIntent(session, entry.appId());
            if (intent == null) {
                require(!locked.exists(), "无迁移意图的应用已存在受管工作区：" + entry.appId());
                checkBatch(session, epoch);
                session.update("""
                        INSERT INTO public.app_source_migration(app_id, migration_id, repository_id, owner_id, epoch,
                                                               source_fingerprint, input_fingerprint, inventory_fingerprint)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """, entry.appId(), UUID.randomUUID(), UUID.randomUUID(), entry.ownerId(), epoch,
                        originalFingerprint, inputFingerprint, inventoryFingerprint);
                intent = loadIntent(session, entry.appId());
                checkpoint.reached(Stage.INTENT_PERSISTED, entry.appId());
            }
            require(intent != null && intent.epoch().equals(epoch) && intent.ownerId() == entry.ownerId()
                    && intent.sourceFingerprint().equals(originalFingerprint)
                    && intent.inputFingerprint().equals(inputFingerprint)
                    && intent.inventoryFingerprint().equals(inventoryFingerprint),
                    "现有迁移意图与盘点、源码或验收记录不一致：" + entry.appId());
            if (intent.completed()) {
                String head = locked.verifyInitialImport(intent.repositoryId(), intent.createdAt(), input.contents());
                verifyRegistered(session, entry, intent, head);
                return null;
            }
            checkBatch(session, epoch);
            String head = locked.initializeImported(intent.repositoryId(), intent.createdAt(), input.contents(), () -> {
                checkpoint.reached(Stage.REPOSITORY_PREPARED, entry.appId());
                checkBatch(session, epoch);
            }, () -> {
                checkpoint.reached(Stage.CANDIDATE_READY, entry.appId());
                checkBatch(session, epoch);
            });
            checkpoint.reached(Stage.WORKSPACE_READY, entry.appId());
            final Intent migration = intent;
            try {
                transaction(connection, () -> {
                    checkBatch(session, epoch);
                    register(session, entry, migration, locked, head);
                    checkpoint.reached(Stage.BEFORE_REGISTRATION_COMMIT, entry.appId());
                    checkBatch(session, epoch);
                    return null;
                });
            } catch (SQLException error) {
                throw new IOException("导入登记事务失败，应用 ID " + entry.appId(), error);
            }
            verifyRegistered(session, entry, loadIntent(session, entry.appId()), head);
            return null;
        });
    }

    private void register(JdbcTemplate session, Entry entry, Intent intent, SourceWorkspace.LockedWorkspace locked,
                          String head) throws IOException {
        var delivery = entry.delivery();
        require(session.update("""
                UPDATE public.app SET source_versioned = TRUE
                WHERE id = ? AND "userId" = ? AND "isDelete" = 0 AND NOT source_versioned AND "codeGenType" = ?
                """, entry.appId(), entry.ownerId(), entry.codeGenType()) == 1, "旧应用绑定发生变化");
        session.update("""
                INSERT INTO public.app_source_workspace(app_id, owner_id, repository_id, workspace_status)
                VALUES (?, ?, ?, 'ACTIVE')
                """, entry.appId(), entry.ownerId(), intent.repositoryId());
        session.update("""
                INSERT INTO public.app_source_legacy_delivery(app_id, preview_relative, download_relative, deploy_key)
                VALUES (?, ?, ?, ?)
                """, entry.appId(), delivery.previewRelative(), delivery.downloadRelative(), delivery.deployKey());
        if (head != null) {
            session.update("""
                    INSERT INTO public.generation_source_revision(app_id, repository_id, revision, commit_id, kind, migration_id)
                    VALUES (?, ?, 1, ?, 'IMPORT', ?)
                    """, entry.appId(), intent.repositoryId(), head, intent.id());
            var state = new SourceWorkspaceState(entry.appId(), entry.ownerId(), intent.repositoryId(), 1,
                    SourceWorkspaceState.Status.ACTIVE, null);
            SourceBackupQueue.enqueueInitialImport(session, state, head, locked);
        }
        require(session.update("""
                UPDATE public.app_source_migration SET commit_id = ?, completed_at = clock_timestamp()
                WHERE app_id = ? AND migration_id = ? AND completed_at IS NULL
                """, head, entry.appId(), intent.id()) == 1, "迁移登记已变化");
    }

    private static void verifyRegistered(JdbcTemplate session, Entry entry, Intent intent, String head) throws IOException {
        require(intent != null && intent.completed() && Objects.equals(intent.commit(), head)
                && yes(session, """
                SELECT EXISTS (
                    SELECT 1 FROM public.app a
                    JOIN public.app_source_workspace w ON w.app_id = a.id AND w.owner_id = a."userId"
                    JOIN public.app_source_legacy_delivery d ON d.app_id = a.id
                    WHERE a.id = ? AND a."userId" = ? AND a.source_versioned AND a."isDelete" = 0
                      AND w.repository_id = ? AND w.workspace_status = 'ACTIVE' AND w.workspace_generation = 1
                      AND d.preview_relative IS NOT DISTINCT FROM ? AND d.download_relative IS NOT DISTINCT FROM ?
                      AND d.deploy_key IS NOT DISTINCT FROM ? AND d.preview_secret IS NOT NULL
                )
                """, entry.appId(), entry.ownerId(), intent.repositoryId(), entry.delivery().previewRelative(),
                entry.delivery().downloadRelative(), entry.delivery().deployKey()), "导入登记未能与源码和旧交付核账");
        int expectedCount = head == null ? 0 : 1;
        require(Integer.valueOf(expectedCount).equals(session.queryForObject("""
                SELECT count(*)::int FROM public.generation_source_revision WHERE app_id = ?
                """, Integer.class, entry.appId())) && Integer.valueOf(expectedCount).equals(session.queryForObject("""
                SELECT count(*)::int FROM public.app_source_backup_queue WHERE app_id = ?
                """, Integer.class, entry.appId())), "导入修订或备份请求数量不一致");
        if (head != null) {
            require(yes(session, """
                    SELECT EXISTS (
                        SELECT 1 FROM public.generation_source_revision r JOIN public.app_source_backup_queue q
                          ON q.app_id = r.app_id AND q.repository_id = r.repository_id AND q.revision = r.revision
                        WHERE r.app_id = ? AND r.repository_id = ? AND r.revision = 1 AND r.kind = 'IMPORT'
                          AND r.task_id IS NULL AND r.migration_id = ? AND r.commit_id = ? AND q.commit_id = r.commit_id
                          AND q.generation = 1 AND q.phase = 'QUEUED'
                    )
                    """, entry.appId(), intent.repositoryId(), intent.id(), head), "导入修订与备份队列没有绑定同一提交");
        }
    }

    private void verifyInventory(JdbcTemplate session, Inventory expected) throws IOException {
        var observed = inventory(session);
        var blocked = observed.apps().stream().filter(entry -> entry.blocked() != null).findFirst();
        require(observed.orphanUnsettled() == 0, "存在没有应用记录的未结算任务");
        require(observed.unmappedDeployments().isEmpty(), "存在没有应用记录的公开部署目录，请核对遗留站点归属");
        if (blocked.isPresent()) {
            throw new IOException("应用 " + blocked.get().appId() + " 阻断切换：" + blocked.get().blocked());
        }
        require(observed.equals(expected), "正式目录、任务或应用记录与盘点不同；请重新只读盘点并核对差异");
    }

    private Inventory inventory(JdbcTemplate session) throws IOException {
        var outputRootPresent = LegacySourceFiles.directoryExists(paths.getCodeOutputRootDir());
        var deploymentRootPresent = LegacySourceFiles.directoryExists(paths.getCodeDeployRootDir());
        var applications = getApps(session, null);
        var result = new ArrayList<Entry>();
        for (var app : applications) {
            try {
                result.add(inspect(session, app, false).entry());
            } catch (IOException invalid) {
                // 不把旧卷上的任意文件名、源码或凭据回显到盘点/日志。
                String reason = invalid.getClass() == IOException.class ? invalid.getMessage() : "旧目录无法安全读取";
                result.add(entry(app, List.of(), NONE, Map.of(), Map.of(), Map.of(), reason));
            }
        }
        long orphanUnsettled = session.queryForObject("""
                SELECT count(*) FROM public.generation_task t LEFT JOIN public.app a ON a.id = t.app_id
                WHERE a.id IS NULL AND (t.status IN ('RUNNING', 'COMMITTING') OR t.cleaned_at IS NULL)
                """, Long.class);
        var knownDeployKeys = new java.util.HashSet<String>();
        applications.forEach(app -> knownDeployKeys.add(app.deployKey()));
        List<String> unmapped = List.of();
        if (deploymentRootPresent) {
            try (var deployments = Files.list(paths.getCodeDeployRootDir())) {
                unmapped = deployments.map(path -> path.getFileName().toString())
                        .filter(key -> key.matches("[A-Za-z0-9]{6}") && !knownDeployKeys.contains(key)).sorted().toList();
            }
        }
        return new Inventory(1, outputRootPresent, deploymentRootPresent, result, orphanUnsettled, unmapped);
    }

    private Observed inspect(JdbcTemplate session, App app, boolean keepBytes) throws IOException {
        require(app.appId() > 0 && app.ownerId() > 0, "应用或所有者 ID 无效");
        require(app.versioned() == (app.workspaceRepo() != null)
                && (!app.versioned() || Objects.equals(app.ownerId(), app.workspaceOwner())), "应用与现有工作区状态冲突");
        Kind kind = app.kind();
        boolean supported = app.type() != null && TYPES.contains(app.type());
        String project = supported ? app.type() + "_" + app.appId() : null;
        var pending = session.query("""
                SELECT task_id, status, workspace_phase, source_repository_id FROM public.generation_task
                WHERE app_id = ? AND (status IN ('RUNNING', 'COMMITTING') OR cleaned_at IS NULL) ORDER BY task_id
                """, (row, index) -> {
            String taskId = row.getObject(1, UUID.class).toString();
            boolean legacy = row.getObject(4, UUID.class) == null;
            String staging = legacy && project != null ? project + "/" + taskId : null;
            return new PendingTask(taskId, row.getString(2), row.getString(3), staging,
                    staging == null ? null : staging + ".bak");
        }, app.appId());
        if (!pending.isEmpty()) {
            return new Observed(entry(app, pending, NONE, Map.of(), Map.of(), Map.of(), "应用存在未结算任务"), null);
        }
        if (project != null && LegacySourceFiles.hasStagingEntries(paths.getCodeStagingRootDir().resolve(project))) {
            return new Observed(entry(app, pending, NONE, Map.of(), Map.of(), Map.of(),
                    "应用 staging 下仍有未结算目录：" + project), null);
        }
        if (kind == Kind.VERSIONED) {
            return new Observed(entry(app, pending, NONE, Map.of(), Map.of(), Map.of(), null), null);
        }
        LegacySourceFiles.Tree deployment = new LegacySourceFiles.Tree(Map.of(), Map.of());
        String deployKey = app.deployKey();
        if (deployKey != null && !deployKey.isEmpty()) {
            require(deployKey.matches("[A-Za-z0-9]{6}"), "旧发布键格式无效");
            var deployDir = paths.getCodeDeployRootDir().resolve(deployKey);
            boolean exists = LegacySourceFiles.directoryExists(deployDir);
            if (exists) {
                deployment = files.readTree(deployDir, LegacySourceFiles.TreeKind.DELIVERY, false);
                require(LegacySourceFiles.usableIndex(deployment), "正式部署缺少可用首页");
            } else {
                require(kind == Kind.DELETED, "有旧发布记录但缺正式部署");
                deployKey = null;
            }
        } else {
            require(kind == Kind.DELETED || !app.hadDeployment(), "有旧发布时间但缺正式部署键");
            deployKey = null;
        }
        if (kind == Kind.DELETED) {
            return new Observed(entry(app, pending, new Delivery(null, null, deployKey), Map.of(), Map.of(),
                    deployment.hashes(), null), null);
        }
        require(project != null, "旧应用生成类型不支持");
        boolean vue = app.type().equals("vue_project");
        Path sourceDir = paths.getCodeOutputRootDir().resolve(project);
        var source = files.readTree(sourceDir, vue ? LegacySourceFiles.TreeKind.VUE_SOURCE
                : LegacySourceFiles.TreeKind.STATIC_SOURCE, keepBytes);
        String previewRelative = vue ? project + "/dist" : project;
        var preview = vue ? files.readTree(sourceDir.resolve("dist"), LegacySourceFiles.TreeKind.DELIVERY, false) : source;
        boolean available = LegacySourceFiles.usableIndex(preview);
        boolean hadDelivery = app.hadSuccess() || app.hadDeployment() || deployKey != null;
        if (source.hashes().isEmpty()) {
            require(!hadDelivery && !app.hadLegacyChat() && preview.hashes().isEmpty(),
                    "有成功交付、旧 AI 回复或正式产物，但缺可信源码");
        } else {
            require(available || (vue && hadDelivery && preview.hashes().isEmpty()), "正式源码缺少可用的旧预览首页");
            require(!vue || source.hashes().containsKey("package.json"), "Vue 正式源码缺少 package.json");
        }
        var delivery = new Delivery(available ? previewRelative : null,
                source.hashes().isEmpty() ? null : project, deployKey);
        return new Observed(entry(app, pending, delivery, source.hashes(), vue ? preview.hashes() : Map.of(),
                deployment.hashes(), null), source);
    }

    private static Entry entry(App app, List<PendingTask> tasks, Delivery delivery, Map<String, String> source,
                               Map<String, String> preview, Map<String, String> deployed, String blocked) {
        String registeredKey = app.deployKey();
        if (registeredKey != null && !registeredKey.matches("[A-Za-z0-9]{6}")) {
            registeredKey = null;
        }
        return new Entry(app.appId(), app.ownerId(), app.type(), app.kind(), app.hadSuccess(), app.hadLegacyChat(),
                registeredKey,
                app.hadDeployment(), app.kind() == Kind.VERSIONED ? app.workspaceRepo() : null,
                delivery, source, preview, deployed, tasks, blocked);
    }

    private static App requireApp(JdbcTemplate session, long id) throws IOException {
        var rows = getApps(session, id);
        require(rows.size() == 1, "应用已不存在：" + id);
        return rows.getFirst();
    }

    private static List<App> getApps(JdbcTemplate session, Long id) {
        boolean hasIntents = yes(session, "SELECT to_regclass('public.app_source_migration') IS NOT NULL");
        String migrationColumn = hasIntents ? "m.app_id IS NOT NULL" : "FALSE";
        String migrationJoin = hasIntents ? "LEFT JOIN public.app_source_migration m ON m.app_id = a.id" : "";
        return session.query("""
                SELECT a.id, a."userId", a."codeGenType", a.source_versioned, a."isDelete" <> 0,
                       a."deployKey", a."deployedTime" IS NOT NULL, w.repository_id, w.owner_id, %s,
                       EXISTS (SELECT 1 FROM public.generation_task t WHERE t.app_id = a.id
                           AND t.source_repository_id IS NULL AND (t.status = 'SUCCEEDED' OR t.result_committed)),
                       EXISTS (SELECT 1 FROM public.chat_history h WHERE h."appId" = a.id AND h."messageType" = 'ai'
                           AND h."isDelete" = 0)
                FROM public.app a LEFT JOIN public.app_source_workspace w ON w.app_id = a.id
                %s %s ORDER BY a.id
                """.formatted(migrationColumn, migrationJoin, id == null ? "" : "WHERE a.id = ?"),
                (row, index) -> new App(row.getLong(1), row.getLong(2), row.getString(3), row.getBoolean(4),
                        row.getBoolean(5), row.getString(6), row.getBoolean(7), row.getObject(8, UUID.class),
                        row.getObject(9, Long.class), row.getBoolean(10), row.getBoolean(11), row.getBoolean(12)),
                id == null ? new Object[0] : new Object[] {id});
    }

    private static Intent loadIntent(JdbcTemplate session, long appId) {
        return session.query("""
                SELECT migration_id, repository_id, owner_id, epoch, source_fingerprint, input_fingerprint,
                       inventory_fingerprint, commit_id, completed_at IS NOT NULL, created_at
                FROM public.app_source_migration WHERE app_id = ?
                """, (row, index) -> new Intent(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getLong(3),
                row.getString(4), row.getString(5), row.getString(6), row.getString(7), row.getString(8), row.getBoolean(9),
                row.getObject(10, OffsetDateTime.class).toInstant()),
                appId).stream().findFirst().orElse(null);
    }

    private String fingerprint(Object value) throws IOException {
        return sha256(json.writeValueAsBytes(value));
    }

    private void checkBatch(JdbcTemplate session, String epoch) throws IOException {
        require(yes(session, """
                SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND pid = pg_backend_pid()
                    AND classid = (CAST(? AS bigint) >> 32)::oid AND objid = (CAST(? AS bigint) & 4294967295)::oid
                    AND objsubid = 1 AND mode = 'ExclusiveLock' AND granted)
                """, LOCK_KEY, LOCK_KEY), "PostgreSQL 源码迁移专用锁丢失");
        barrier.requireSourceMigration(epoch);
    }

    private static <T> T withApplication(Connection connection, JdbcTemplate session, long appId, Work<T> body)
            throws IOException, SQLException {
        String admission = "admission:" + appId;
        String delivery = "delivery:" + appId;
        require(yes(session, "SELECT pg_try_advisory_lock(hashtextextended(?, 0))", admission), "应用准入未排空：" + appId);
        try {
            require(yes(session, "SELECT pg_try_advisory_lock(hashtextextended(?, 0))", delivery), "应用交付未排空：" + appId);
            try {
                return body.run();
            } finally {
                unlock(connection, session, "SELECT pg_advisory_unlock(hashtextextended(?, 0))", delivery);
            }
        } finally {
            unlock(connection, session, "SELECT pg_advisory_unlock(hashtextextended(?, 0))", admission);
        }
    }

    private static void unlock(Connection connection, JdbcTemplate session, String sql, Object arg)
            throws IOException, SQLException {
        try {
            require(yes(session, sql, arg), "迁移会话锁意外丢失");
        } catch (RuntimeException | IOException failure) {
            connection.abort(Runnable::run);
            throw failure;
        }
    }

    private static JdbcTemplate session(Connection connection) {
        return new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    }

    private static boolean yes(JdbcTemplate session, String sql, Object... args) {
        return Boolean.TRUE.equals(session.queryForObject(sql, Boolean.class, args));
    }

    private static <T> T transaction(Connection connection, Work<T> body) throws SQLException, IOException {
        connection.setAutoCommit(false);
        try {
            T result = body.run();
            connection.commit();
            connection.setAutoCommit(true);
            return result;
        } catch (IOException | SQLException | RuntimeException | Error failure) {
            try {
                connection.rollback();
                connection.setAutoCommit(true);
            } catch (SQLException cleanup) {
                failure.addSuppressed(cleanup);
                try {
                    connection.abort(Runnable::run);
                } catch (SQLException abort) {
                    failure.addSuppressed(abort);
                }
            }
            throw failure;
        }
    }

    private static void checkDistinctRoots(List<Path> roots) {
        for (int i = 0; i < roots.size(); i++) {
            for (int j = i + 1; j < roots.size(); j++) {
                var a = roots.get(i);
                var b = roots.get(j);
                if (a.startsWith(b) || b.startsWith(a)) {
                    throw new IllegalArgumentException("迁移的各工作卷和验收目录必须彼此独立");
                }
            }
        }
    }

    enum Stage { INTENT_PERSISTED, REPOSITORY_PREPARED, CANDIDATE_READY, WORKSPACE_READY, BEFORE_REGISTRATION_COMMIT }

    @FunctionalInterface
    interface MigrationCheckpoint {
        void reached(Stage stage, long appId) throws IOException;
    }

    @FunctionalInterface
    private interface Work<T> {
        T run() throws IOException, SQLException;
    }

    enum Kind { LEGACY, VERSIONED, DELETED }

    record Inventory(int version, boolean outputRootPresent, boolean deploymentRootPresent, List<Entry> apps,
                     long orphanUnsettled, List<String> unmappedDeployments) { }

    record Entry(long appId, long ownerId, String codeGenType, Kind kind, boolean hadSuccess, boolean hadLegacyChat,
                 String registeredDeployKey,
                 boolean hadDeployment, UUID existingVersionedRepository, Delivery delivery, Map<String, String> sourceFiles,
                 Map<String, String> vuePreviewFiles, Map<String, String> deployedFiles, List<PendingTask> pending, String blocked) { }

    record Delivery(String previewRelative, String downloadRelative, String deployKey) { }

    record PendingTask(String taskId, String status, String phase, String stagingRelative, String backupRelative) { }

    record Result(int total, int imported, int versioned, int deleted) { }

    private record Observed(Entry entry, LegacySourceFiles.Tree tree) { }

    private record App(long appId, long ownerId, String type, boolean versioned, boolean deleted, String deployKey,
                       boolean hadDeployment, UUID workspaceRepo, Long workspaceOwner, boolean hasIntent, boolean hadSuccess,
                       boolean hadLegacyChat) {
        private Kind kind() {
            return deleted ? Kind.DELETED : versioned && !hasIntent ? Kind.VERSIONED : Kind.LEGACY;
        }
    }

    private record Intent(UUID id, UUID repositoryId, long ownerId, String epoch, String sourceFingerprint,
                          String inputFingerprint, String inventoryFingerprint, String commit, boolean completed,
                          Instant createdAt) { }
}

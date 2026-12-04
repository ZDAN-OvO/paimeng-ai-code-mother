package com.zdan.paimengaicodemother.source.migration;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import com.zdan.paimengaicodemother.task.TaskRedisConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 显式启动的离线入口。不扫描应用组件，也不启动定时任务或 HTTP 服务。 */
public final class LegacySourceMigrationCommand {
    private static final Pattern TRANSACTION_CONTROL = Pattern.compile(
            "(?im)^\\s*(?:BEGIN|START\\s+TRANSACTION|COMMIT|ROLLBACK|END|ABORT)\\b");

    private LegacySourceMigrationCommand() { }

    public static void main(String[] args) {
        try {
            run(args, System.getenv());
        } catch (IOException failure) {
            // JSON 解析与底层文件异常可能引用输入样本；不要输出其路径或内容。
            String detail = failure.getClass() == IOException.class ? failure.getMessage() : "迁移文件无效或无法读取";
            System.err.println("SOURCE_MIGRATION_BLOCKED " + detail);
            System.exit(1);
        } catch (SQLException | DataAccessException failure) {
            System.err.println("SOURCE_MIGRATION_BLOCKED PostgreSQL 操作失败（" + failure.getClass().getSimpleName() + "）");
            System.exit(1);
        } catch (RuntimeException failure) {
            System.err.println("SOURCE_MIGRATION_BLOCKED 配置、停写批次或服务不可验证（"
                    + failure.getClass().getSimpleName() + "）");
            System.exit(1);
        }
    }

    static void run(String[] args, Map<String, String> env) throws IOException, SQLException {
        boolean inventory = args.length == 1 && "inventory".equals(args[0]);
        boolean apply = args.length == 6 && "apply".equals(args[0]);
        if (!inventory && !apply) {
            throw new IOException("用法：inventory | apply <epoch> <inventory.json> <vue-evidence-root> <sql14> <sql15>");
        }
        var json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        var paths = new WorkspaceProperties(required(env, "PAIMENG_WORKSPACE_ROOT"),
                env.getOrDefault("PAIMENG_WORKSPACE_CODE_OUTPUT_ROOT_DIR", "code_output"),
                env.getOrDefault("PAIMENG_WORKSPACE_CODE_STAGING_ROOT_DIR", "code_staging"),
                env.getOrDefault("PAIMENG_WORKSPACE_CODE_DEPLOY_ROOT_DIR", "code_deploy"), "screenshots",
                env.getOrDefault("PAIMENG_WORKSPACE_SOURCE_ROOT_DIR", "source"));
        var source = new DriverManagerDataSource(required(env, "SPRING_DATASOURCE_URL"),
                required(env, "SPRING_DATASOURCE_USERNAME"), env.getOrDefault("SPRING_DATASOURCE_PASSWORD", ""));
        var guard = new SourceContentGuard(new ChatImageProperties(env.getOrDefault("COS_PRIVATE_CLIENT_BUCKET", ""), 900));
        if (!paths.getRoot().getFileSystem().supportedFileAttributeViews().contains("unix")) {
            throw new IOException("旧应用盘点和迁移要求支持 Unix 链接校验的工作卷");
        }
        if (inventory) {
            var migration = new LegacySourceMigration(source, paths, null, json, guard, (stage, id) -> { });
            System.out.println(json.writerWithDefaultPrettyPrinter().writeValueAsString(migration.inventory()));
            return;
        }
        required(env, "TASK_REDIS_URL");
        String epoch = args[1];
        LegacySourceFiles.require(epoch.matches("[A-Za-z0-9_-]{1,128}"), "停写批次 ID 格式无效");
        var expected = json.readValue(LegacySourceFiles.readSingle(absolute(args[2])), LegacySourceMigration.Inventory.class);
        var schema = List.of(ddl(args[4], "14_java_source_migration.sql"), ddl(args[5], "15_java_source_legacy_preview.sql"));
        try (var context = new AnnotationConfigApplicationContext(TaskRedisConfig.class)) {
            var barrier = new WriteBarrier(context.getBean("taskRedisTemplate", StringRedisTemplate.class),
                    env.getOrDefault("WRITE_BARRIER_NAMESPACE", "paimeng:cutover"));
            var migration = new LegacySourceMigration(source, paths, barrier, json, guard, (stage, id) -> { });
            var result = migration.apply(epoch, expected, absolute(args[3]), schema);
            System.out.printf("SOURCE_MIGRATION_VERIFIED epoch=%s total=%d imported=%d versioned=%d deleted=%d%n",
                    epoch, result.total(), result.imported(), result.versioned(), result.deleted());
        }
    }

    private static String ddl(String raw, String filename) throws IOException {
        Path file = absolute(raw);
        LegacySourceFiles.require(filename.equals(file.getFileName().toString()), "DDL 文件名与迁移顺序不符：" + filename);
        String script = new String(LegacySourceFiles.readSingle(file), StandardCharsets.UTF_8);
        LegacySourceFiles.require(!script.isBlank() && !TRANSACTION_CONTROL.matcher(script).find(),
                "DDL 必须由迁移入口控制事务：" + filename);
        return script;
    }

    private static Path absolute(String value) {
        return Path.of(value).toAbsolutePath().normalize();
    }

    private static String required(Map<String, String> env, String name) throws IOException {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw new IOException("缺少环境变量 " + name);
        }
        return value;
    }
}

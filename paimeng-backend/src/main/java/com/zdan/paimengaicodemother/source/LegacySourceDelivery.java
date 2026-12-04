package com.zdan.paimengaicodemother.source;

import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.DeliveryState;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.LegacyPreview;
import com.zdan.paimengaicodemother.task.WorkspaceResponseSnapshot;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 已迁入应用的正式旧交付目录仅供读取，永不从旧 staging 或新草稿回填。 */
@Component
public final class LegacySourceDelivery {
    private static final Pattern TOKEN = Pattern.compile("([1-9][0-9]{0,11})[.]([A-Za-z0-9_-]{43})");
    private static final Set<String> LEGACY_ZIP_IGNORED = Set.of("node_modules", ".git", "dist", "build",
            ".DS_Store", ".env", "target", ".mvn", ".idea", ".vscode");
    // 这些名称不入版本化仓库，但在原下载范围内，不是受保护的凭据或版本库元数据。
    private static final Set<String> LEGACY_ZIP_COMPATIBLE = Set.of(".vite", ".next", ".nuxt", ".output",
            "coverage", "__pycache__", "thumbs.db");
    private static final long PREVIEW_WINDOW_SECONDS = 15 * 60;

    private final JdbcTemplate db;
    private final Path outputRoot;
    private final SourceWorkspace volume;
    private final DeployProperties deployment;

    @Autowired
    public LegacySourceDelivery(DataSource dataSource, WorkspaceProperties paths, DeployProperties deployment) {
        this(new JdbcTemplate(dataSource), paths.getCodeOutputRootDir(),
                new SourceWorkspace(paths.getSourceRootDir()), deployment);
    }

    LegacySourceDelivery(JdbcTemplate db, Path outputRoot, SourceWorkspace volume, DeployProperties deployment) {
        this.db = db;
        this.outputRoot = outputRoot;
        this.volume = volume;
        this.deployment = deployment;
    }

    public DeliveryState status(SourceWorkspaceState owner, DeliveryState fixed) {
        Mapping mapping = findLive(owner.appId());
        if (mapping == null || !mapping.belongsTo(owner)) {
            return fixed;
        }
        LegacyPreview preview = fixed.preview() == null ? issuePreview(mapping) : null;
        String legacyPublicationUrl = fixed.publication() == null && validDeployKey(mapping.deployKey())
                ? deployment.getDeployUrl(mapping.deployKey()) : null;
        return new DeliveryState(fixed.preview(), fixed.publication(), preview, legacyPublicationUrl);
    }

    /** 同一应用的既有旧链接全部作废；下一次状态查询用新的签名种子签发。 */
    public boolean revoke(SourceWorkspaceState owner, Ticket ticket) {
        Objects.requireNonNull(ticket);
        return withVolume(owner.appId(), ignored -> {
            Mapping mapping = findLive(owner.appId());
            if (mapping == null || !mapping.belongsTo(owner) || !mapping.hasLegacyPreview()) {
                return false;
            }
            return db.update("""
                    UPDATE public.app_source_legacy_delivery SET preview_secret = gen_random_uuid()
                    WHERE app_id = ? AND preview_secret = ?
                    """, mapping.appId(), mapping.secret()) == 1;
        });
    }

    /** 每个请求（包括入口页）在复制内容前复核同一应用、映射、期限和墓碑。 */
    public WorkspaceResponseSnapshot preview(long appId, String token, String resource) throws IOException {
        if (appId <= 0 || token == null) {
            return null;
        }
        var parsed = TOKEN.matcher(token);
        if (!parsed.matches()) {
            return null;
        }
        long expiry = Long.parseLong(parsed.group(1));
        String signature = parsed.group(2);
        // 不为任意猜测的应用 ID 创建卷锁；已通过鉴权的请求在锁内再复核一次。
        if (!allows(findLive(appId), expiry, signature)) {
            return null;
        }
        return volume.withLock(Long.toString(appId), ignored -> {
            Mapping mapping = findLive(appId);
            if (!allows(mapping, expiry, signature)) {
                return null;
            }
            try {
                Path directory = checkedDirectory(mapping.previewRelative());
                Path file = directory.resolve(SourcePaths.relative(resource));
                checkedDirectories(file.getParent());
                checkedFile(file);
                return WorkspaceResponseSnapshot.create(output -> {
                    try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                        input.transferTo(output);
                    }
                });
            } catch (IOException | IllegalArgumentException | UncheckedIOException unsafe) {
                return null;
            }
        });
    }

    /** 返回 false 时继续使用正常版本化下载；无旧下载的迁入应用不能下载导入草稿。 */
    public boolean download(SourceWorkspaceState owner, HttpServletResponse response) throws IOException {
        Mapping initial = findLive(owner.appId());
        if (initial == null || !initial.belongsTo(owner) || initial.fixedDelivered()) {
            return false;
        }
        try (var snapshot = volume.withLock(Long.toString(owner.appId()), ignored -> {
            Mapping mapping = findLive(owner.appId());
            if (mapping == null || !mapping.belongsTo(owner)) {
                throw noDownload();
            }
            if (mapping.fixedDelivered()) {
                return null;
            }
            if (mapping.project() == null || !mapping.project().equals(mapping.downloadRelative())) {
                throw noDownload();
            }
            try {
                Path project = checkedDirectory(mapping.downloadRelative());
                return WorkspaceResponseSnapshot.create(output -> {
                    try (var zip = new ZipOutputStream(output)) {
                        zipProject(project, zip);
                    }
                });
            } catch (IOException | UncheckedIOException unsafe) {
                throw noDownload();
            }
        })) {
            if (snapshot == null) {
                return false;
            }
            response.setContentType("application/zip");
            response.setHeader("Content-Disposition", "attachment; filename=\"" + owner.appId() + ".zip\"");
            response.setHeader("Cache-Control", "private, no-store");
            snapshot.send(response);
            return true;
        }
    }

    private LegacyPreview issuePreview(Mapping mapping) {
        if (!mapping.hasLegacyPreview()) {
            return null;
        }
        try {
            Path index = checkedDirectory(mapping.previewRelative()).resolve("index.html");
            checkedFile(index);
            if (Files.size(index) == 0) {
                return null;
            }
        } catch (IOException unsafe) {
            return null;
        }
        // 状态刷新在同一时间段返回同一链接，避免预览在聊天状态刷新时反复重载。
        long expiry = Math.floorDiv(mapping.now().getEpochSecond(), PREVIEW_WINDOW_SECONDS)
                * PREVIEW_WINDOW_SECONDS + 2 * PREVIEW_WINDOW_SECONDS;
        String token = expiry + "." + signature(mapping, expiry);
        return new LegacyPreview("/api/static/legacy/" + mapping.appId() + "/" + token + "/",
                Instant.ofEpochSecond(expiry));
    }

    private static boolean allows(Mapping mapping, long expiry, String provided) {
        return mapping != null && mapping.hasLegacyPreview() && expiry > mapping.now().getEpochSecond()
                && MessageDigest.isEqual(signature(mapping, expiry).getBytes(StandardCharsets.US_ASCII),
                        provided.getBytes(StandardCharsets.US_ASCII));
    }

    private static String signature(Mapping mapping, long expiry) {
        String payload = "legacy-preview:" + mapping.appId() + ":" + mapping.ownerId() + ":"
                + mapping.repository() + ":" + mapping.previewRelative() + ":" + expiry;
        try {
            Mac signer = Mac.getInstance("HmacSHA256");
            signer.init(new SecretKeySpec(mapping.secret().toString().getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    signer.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException missingAlgorithm) {
            throw new IllegalStateException("缺少旧预览签名算法", missingAlgorithm);
        }
    }

    private Mapping findLive(long appId) {
        return db.query("""
                SELECT a.id, w.owner_id, w.repository_id, a."codeGenType", d.preview_relative, d.download_relative,
                       CASE WHEN a."deployKey" = d.deploy_key THEN d.deploy_key END AS deploy_key,
                       d.preview_secret, statement_timestamp() AS db_time,
                       EXISTS (SELECT 1 FROM public.app_source_artifact v
                           WHERE v.app_id = a.id AND v.repository_id = w.repository_id
                               AND v.ready AND NOT v.history) AS fixed_delivered
                FROM public.app_source_legacy_delivery d
                JOIN public.app a ON a.id = d.app_id
                JOIN public.app_source_workspace w ON w.app_id = a.id AND w.owner_id = a."userId"
                WHERE a.id = ? AND a.source_versioned AND a."isDelete" = 0
                    AND w.workspace_status <> 'DELETING' AND w.deletion_requested_at IS NULL
                """, (row, ordinal) -> new Mapping(row.getLong("id"), row.getLong("owner_id"),
                row.getObject("repository_id", UUID.class), row.getString("codeGenType"), row.getString("preview_relative"),
                row.getString("download_relative"), row.getString("deploy_key"), row.getObject("preview_secret", UUID.class),
                row.getObject("db_time", OffsetDateTime.class).toInstant(), row.getBoolean("fixed_delivered")),
                appId).stream().findFirst().orElse(null);
    }

    private Path checkedDirectory(String relative) throws IOException {
        Path directory = outputRoot.resolve(relative);
        checkedDirectories(directory);
        return directory;
    }

    private static void checkedDirectories(Path directory) throws IOException {
        SourcePaths.checkedDirectories(directory.getRoot(), directory);
        if (!directory.toRealPath().equals(directory)) {
            throw new IOException("旧交付目录不能重定向");
        }
    }

    private static void checkedFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || !file.toRealPath().equals(file)) {
            throw new IOException("旧交付资源不是直接普通文件");
        }
        if (file.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            SourcePaths.singleFile(file);
        }
    }

    private static void zipProject(Path project, ZipOutputStream zip) throws IOException {
        Files.walkFileTree(project, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                if (!directory.equals(project) && !zipAllowed(directory.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                checkedDirectories(directory);
                if (!directory.equals(project)) {
                    zip.putNextEntry(new ZipEntry(zipName(project, directory) + "/"));
                    zip.closeEntry();
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (zipAllowed(file.getFileName().toString())) {
                    checkedFile(file);
                    zip.putNextEntry(new ZipEntry(zipName(project, file)));
                    try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                        input.transferTo(zip);
                    }
                    zip.closeEntry();
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean zipAllowed(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (LEGACY_ZIP_IGNORED.contains(name) || lower.endsWith(".log") || lower.endsWith(".tmp")
                || lower.endsWith(".cache")) {
            return false;
        }
        if (LEGACY_ZIP_COMPATIBLE.contains(lower)) {
            return true;
        }
        try {
            SourcePaths.relative(name);
            return true;
        } catch (IllegalArgumentException unsafe) {
            return false;
        }
    }

    private static String zipName(Path project, Path item) {
        return project.relativize(item).toString().replace(java.io.File.separatorChar, '/');
    }

    private <T> T withVolume(long appId, SourceWorkspace.LockedOperation<T> work) {
        try {
            return volume.withLock(Long.toString(appId), work);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static BusinessException noDownload() {
        return new BusinessException(ErrorCode.NOT_FOUND_ERROR, "应用没有可下载的旧交付代码，请先成功构建");
    }

    private static boolean validDeployKey(String key) {
        return key != null && key.matches("[A-Za-z0-9]{6}");
    }

    private record Mapping(long appId, long ownerId, UUID repository, String type, String previewRelative,
                           String downloadRelative, String deployKey, UUID secret, Instant now, boolean fixedDelivered) {
        boolean belongsTo(SourceWorkspaceState owner) {
            return owner.appId() == appId && owner.ownerId() == ownerId && owner.repositoryId().equals(repository);
        }

        String project() {
            return "html".equals(type) || "multi_file".equals(type) || "vue_project".equals(type)
                    ? type + "_" + appId : null;
        }

        boolean hasLegacyPreview() {
            String project = project();
            String expected = "vue_project".equals(type) ? project + "/dist" : project;
            return !fixedDelivered && project != null && expected.equals(previewRelative);
        }
    }
}

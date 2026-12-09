package com.zdan.paimengaicodemother.service.impl;

import cn.hutool.core.util.StrUtil;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.exception.ThrowUtils;
import com.zdan.paimengaicodemother.service.ProjectDownloadService;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import com.zdan.paimengaicodemother.task.WorkspaceFiles;
import com.zdan.paimengaicodemother.task.WorkspaceResponseSnapshot;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 项目下载服务实现
 *
 * @author LXH
 */
@Service
@Slf4j
public class ProjectDownloadServiceImpl implements ProjectDownloadService {
    private final GenerationTaskStore taskStore;
    private final WorkspaceFiles files;

    public ProjectDownloadServiceImpl(GenerationTaskStore taskStore) {
        this(taskStore, new WorkspaceFiles(new ChatImageProperties("", 900)));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ProjectDownloadServiceImpl(GenerationTaskStore taskStore, WorkspaceFiles files) {
        this.taskStore = taskStore;
        this.files = files;
    }

    /**
     * 需要过滤的文件和目录名称
     */
    private static final Set<String> IGNORED_NAMES = Set.of(
            "node_modules",
            ".git",
            "dist",
            "build",
            ".DS_Store",
            ".env",
            "target",
            ".mvn",
            ".idea",
            ".vscode"
    );

    /**
     * 需要过滤的文件扩展名
     */
    private static final Set<String> IGNORED_EXTENSIONS = Set.of(
            ".log",
            ".tmp",
            ".cache"
    );


    @Override
    public void downloadProjectAsZip(long appId, String projectPath, String downloadFileName, HttpServletResponse response) {
        // 基础校验
        ThrowUtils.throwIf(StrUtil.isBlank(projectPath), ErrorCode.PARAMS_ERROR, "项目路径不能为空");
        ThrowUtils.throwIf(StrUtil.isBlank(downloadFileName), ErrorCode.PARAMS_ERROR, "下载文件名不能为空");
        Path project = Path.of(projectPath);
        try (var snapshot = taskStore.snapshotDeliveredWorkspace(appId, () -> {
            ThrowUtils.throwIf(!Files.isDirectory(project, LinkOption.NOFOLLOW_LINKS), ErrorCode.NOT_FOUND_ERROR,
                    "应用代码不存在，请先生成代码");
            return WorkspaceResponseSnapshot.create(output -> zip(project, output));
        })) {
            response.setContentType("application/zip");
            response.setHeader("Content-Disposition", String.format("attachment; filename=\"%s.zip\"", downloadFileName));
            snapshot.send(response);
        } catch (IOException | UncheckedIOException e) {
            log.error("打包下载项目失败", e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "打包下载项目失败");
        }
    }

    private void zip(Path root, OutputStream output) throws IOException {
        WorkspaceFiles.directory(root);
        try (var zip = new ZipOutputStream(output, StandardCharsets.UTF_8)) {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
                    if (!path.equals(root)) {
                        if (ignored(path)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        try {
                            WorkspaceFiles.directory(path);
                        } catch (IOException error) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    if (!attributes.isRegularFile() || ignored(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path relative = root.relativize(file);
                    try {
                        WorkspaceFiles.regularFile(root, relative);
                    } catch (IOException error) {
                        return FileVisitResult.CONTINUE;
                    }
                    byte[] text = WorkspaceFiles.textual(file) ? files.verifiedPreview(file) : null;
                    zip.putNextEntry(new ZipEntry(relative.toString().replace(java.io.File.separatorChar, '/')));
                    if (text == null) {
                        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                            in.transferTo(zip);
                        }
                    } else {
                        zip.write(text);
                    }
                    zip.closeEntry();
                    return FileVisitResult.CONTINUE;
                }
            });
        }
    }

    private static boolean ignored(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return !WorkspaceFiles.canonicalName(name) || WorkspaceFiles.privateName(name)
                || IGNORED_NAMES.contains(name) || IGNORED_EXTENSIONS.stream().anyMatch(name::endsWith);
    }
}

package com.zdan.paimengaicodemother.task;

import com.zdan.paimengaicodemother.ai.enums.CodeGenTypeEnum;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

final class WorkspaceValidation {
    private WorkspaceValidation() { }

    static boolean vue(String type) {
        return CodeGenTypeEnum.VUE_PROJECT.getValue().equals(type);
    }

    static List<WorkspaceFiles.Entry> verifiedFiles(WorkspaceFiles files, Path root, String type,
                                                     WorkspaceGit.State git, GenerationTask validation,
                                                     boolean requireWorktree) throws IOException {
        if (!"ready".equals(git.repositoryState()) || git.treeOid() == null || validation == null
                || !git.treeOid().equals(validation.validationTreeOid())) {
            throw new IOException("当前源码树尚未通过验证");
        }
        return checkedReceipt(files, root, type, git, validation.validationArtifactDigest(), requireWorktree);
    }

    static List<WorkspaceFiles.Entry> checkedReceipt(WorkspaceFiles files, Path root, String type,
                                                      WorkspaceGit.State git, String artifactDigest,
                                                      boolean requireWorktree) throws IOException {
        if (!vue(type)) {
            return WorkspaceGit.trackedFiles(root, git.treeOid(), files, requireWorktree);
        }
        var artifacts = files.verifiedFiles(root.resolve("dist"), false, true);
        WorkspaceFiles.requireIndex(artifacts);
        if (artifactDigest == null || !artifactDigest.equals(WorkspaceFiles.digest(artifacts))) {
            throw new IOException("Vue 产物与验证回执不一致");
        }
        return artifacts;
    }

    static List<GenerationTaskStore.UnpublishedImage> unpublishedReferences(GenerationTaskStore.Session session,
                                                                           List<WorkspaceFiles.Entry> files)
            throws IOException {
        var unpublished = session.unpublishedImages();
        var urls = unpublished.stream().map(GenerationTaskStore.UnpublishedImage::url).collect(Collectors.toSet());
        var content = files.stream().filter(entry -> WorkspaceFiles.textual(entry.file()))
                .collect(Collectors.toMap(entry -> entry.file().toAbsolutePath().normalize(), Function.identity()));
        var referenced = PublishedImageManifest.referencedUrls(List.copyOf(content.keySet()), urls,
                path -> content.get(path).readText());
        return unpublished.stream().filter(image -> referenced.contains(image.url())).toList();
    }

    static List<ImageAssetReservation> manifest(GenerationTaskStore.Session session, GenerationTask task,
                                                List<WorkspaceFiles.Entry> files) throws IOException {
        List<ImageAssetReservation> result = new ArrayList<>();
        Map<Long, ImageAssetReservation> reserved = task.imageAssetReservations().stream()
                .filter(asset -> task.id().equals(asset.taskId()))
                .collect(Collectors.toMap(ImageAssetReservation::imageId, Function.identity(), (first, next) -> first));
        for (var image : unpublishedReferences(session, files)) {
            if (image.appId() != task.appId() || image.userId() != task.userId()) {
                throw new WorkspaceConflict("MATERIAL_PENDING", "页面引用了不属于本应用的未公开图片，请移除引用");
            }
            ImageAssetReservation reservation = reserved.get(image.id());
            if (reservation == null || !image.url().equals(reservation.publicUrl())) {
                throw new WorkspaceConflict("MATERIAL_PENDING",
                        "页面引用了尚未公开的图片，请在本轮重新预留图片 " + image.id() + " 或移除引用");
            }
            result.add(reservation);
        }
        return List.copyOf(result);
    }
}

package com.zdan.paimengaicodemother.source.guard;

import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.utils.SensitiveImageReferences;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public final class SourceContentGuard {
    private static final Pattern INLINE_CREDENTIAL = Pattern.compile(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"
                    + "|\\b(?:sk-(?:proj-)?|gh[pousr]_|github_pat_)[A-Za-z0-9_-]{12,}"
                    + "|\\b(?:Bearer|Basic)\\s+[A-Za-z0-9_+./=~-]{12,}"
                    + "|\\b(?:api[_-]?key|access[_-]?token|client[_-]?secret|password|secret[_-]?key)"
                    + "[\"']?\\s*[:=]\\s*(?:\"[^\"\\r\\n]{6,}\"|'[^'\\r\\n]{6,}')"
                    + "|://[^/\\s:@]+:[^/\\s@]+@",
            Pattern.CASE_INSENSITIVE);

    private final SensitiveImageReferences privateImages;

    public SourceContentGuard(ChatImageProperties properties) {
        privateImages = new SensitiveImageReferences(properties.privateBucket());
    }

    public Optional<Category> check(byte[] contents) {
        String text = new String(contents, StandardCharsets.UTF_8);
        if (INLINE_CREDENTIAL.matcher(text).find()) {
            return Optional.of(Category.CREDENTIAL);
        }
        if (privateImages.contains(text)) {
            return Optional.of(Category.PRIVATE_IMAGE);
        }
        return Optional.empty();
    }

    public Optional<Violation> checkDraft(LockedWorkspace workspace) throws IOException {
        for (String path : workspace.listDraft()) {
            Optional<Category> category = check(workspace.read(path));
            if (category.isPresent()) {
                return Optional.of(new Violation(path, category.get()));
            }
        }
        return Optional.empty();
    }

    public enum Category {
        CREDENTIAL,
        PRIVATE_IMAGE
    }

    /** 路径只供授权修复流程使用，普通生成响应只返回类别。 */
    public record Violation(String path, Category category) {
    }
}

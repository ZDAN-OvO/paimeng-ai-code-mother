package com.zdan.paimengaicodemother.controller;

import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.source.LegacySourceDelivery;
import com.zdan.paimengaicodemother.source.SourceArtifacts;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import com.zdan.paimengaicodemother.task.WorkspaceResponseSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 静态资源访问
 *
 * @author LXH
 */
@RestController
@RequestMapping("/static")
public class StaticResourceController {

    private static final String EDITOR_SCRIPT = "_visual-editor.js";
    private static final Pattern PROJECT_NAME = Pattern.compile("(?:html|multi_file|vue_project)_([0-9]+)");
    private static final String HTML_GAP = "\\s*(?:<!--.*?-->\\s*)*";
    private static final String HTML_TAG_END = """
            (?:[^"'<>]++|"[^"]*"|'[^']*')*>""";
    private static final Pattern HTML_START = Pattern.compile(
            "\uFEFF?" + HTML_GAP
                    + "(?:<!doctype\\s+[^>]*>" + HTML_GAP + ")?"
                    + "(?:<html(?=[\\s>])" + HTML_TAG_END + HTML_GAP + ")?"
                    + "(?:<head(?=[\\s>])" + HTML_TAG_END + ")?",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private final WorkspaceProperties workspaceProperties;
    private final GenerationTaskStore taskStore;

    private final SourceWorkspaceStore sourceStates;
    private final SourceArtifacts sourceArtifacts;
    private final LegacySourceDelivery legacyDelivery;

    public StaticResourceController(WorkspaceProperties workspaceProperties, GenerationTaskStore taskStore) {
        this(workspaceProperties, taskStore, null, null, null);
    }

    @Autowired
    public StaticResourceController(WorkspaceProperties workspaceProperties, GenerationTaskStore taskStore,
                                    SourceWorkspaceStore sourceStates, SourceArtifacts sourceArtifacts,
                                    LegacySourceDelivery legacyDelivery) {
        this.workspaceProperties = workspaceProperties;
        this.taskStore = taskStore;
        this.sourceStates = sourceStates;
        this.sourceArtifacts = sourceArtifacts;
        this.legacyDelivery = legacyDelivery;
    }

    @GetMapping("/" + EDITOR_SCRIPT)
    public ResponseEntity<Resource> serveVisualEditor() {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "application/javascript; charset=UTF-8")
                .body(new ClassPathResource("preview/visual-editor.js"));
    }

    /**
     * 提供静态资源访问，支持目录重定向
     * 从独立预览来源读取应用产物。
     */
    @GetMapping("/{deployKey}/**")
    public void serveStaticResource(
            @PathVariable String deployKey,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        var project = PROJECT_NAME.matcher(deployKey);
        if (!project.matches()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        long appId;
        try {
            appId = Long.parseLong(project.group(1));
        } catch (NumberFormatException invalidId) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        if (sourceStates != null && sourceStates.isVersioned(appId)) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        String matched = (String) request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE);
        String resourcePath = matched.substring(("/static/" + deployKey).length());
        if (resourcePath.isEmpty()) {
            taskStore.snapshotDeliveredWorkspace(appId, () -> null);
            response.setStatus(HttpServletResponse.SC_MOVED_PERMANENTLY);
            response.setHeader(HttpHeaders.LOCATION, request.getRequestURI() + "/");
            return;
        }
        try (var snapshot = taskStore.snapshotDeliveredWorkspace(appId, () -> snapshot(deployKey, resourcePath))) {
            if (snapshot == null) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            response.setContentType(getContentTypeWithCharset(resourcePath.equals("/") ? "index.html" : resourcePath));
            snapshot.send(response);
        }
    }

    @GetMapping("/v/{capability}/**")
    public void serveVersionedResource(@PathVariable String capability, HttpServletRequest request,
                                       HttpServletResponse response) throws IOException {
        setPreviewHeaders(response);
        UUID token;
        try {
            token = UUID.fromString(capability);
        } catch (IllegalArgumentException invalid) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        String matched = (String) request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE);
        String suffix = matched.substring(("/static/v/" + capability).length());
        if (sourceArtifacts == null || !token.toString().equals(capability) || !suffix.startsWith("/")) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        String resource = suffix.equals("/") ? "index.html" : suffix.substring(1);
        try (var snapshot = sourceArtifacts.snapshot(token, resource, (file, editable, output) -> {
            if (editable && resource.endsWith(".html")) {
                output.write(previewHtml(file, "/v" + suffix));
            } else {
                Files.copy(file, output);
            }
        })) {
            if (snapshot == null) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            sendPreview(resource, snapshot, response);
        }
    }

    @GetMapping("/legacy/{appId}/{capability}/**")
    public void serveLegacyResource(@PathVariable String appId, @PathVariable String capability,
                                    HttpServletRequest request, HttpServletResponse response) throws IOException {
        setPreviewHeaders(response);
        long id;
        try {
            id = Long.parseLong(appId);
        } catch (NumberFormatException invalidId) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        String prefix = "/static/legacy/" + appId + "/" + capability + "/";
        String matched = (String) request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE);
        if (legacyDelivery == null || id <= 0 || !Long.toString(id).equals(appId) || !matched.startsWith(prefix)) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        String resource = matched.length() == prefix.length() ? "index.html" : matched.substring(prefix.length());
        try (var snapshot = legacyDelivery.preview(id, capability, resource)) {
            if (snapshot == null) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            sendPreview(resource, snapshot, response);
        }
    }

    private void sendPreview(String resource, WorkspaceResponseSnapshot snapshot, HttpServletResponse response)
            throws IOException {
        String type = getContentTypeWithCharset(resource);
        response.setContentType(type.equals("application/octet-stream")
                ? MediaTypeFactory.getMediaType(resource).map(Object::toString).orElse(type)
                : type);
        snapshot.send(response);
    }

    private static void setPreviewHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    private WorkspaceResponseSnapshot snapshot(String deployKey, String resourcePath) {
        if (!resourcePath.startsWith("/") || resourcePath.indexOf('\\') >= 0 || resourcePath.indexOf(':') >= 0) {
            return null;
        }
        try {
            Path relative = Path.of(resourcePath.equals("/") ? "index.html" : resourcePath.substring(1));
            for (Path part : relative) {
                if (part.toString().equals("..")) {
                    return null;
                }
            }
            Path root = workspaceProperties.getCodeOutputRootDir().toRealPath();
            Path app = root.resolve(deployKey);
            if (relative.getRoot() != null || !app.toRealPath().equals(app)) {
                return null;
            }
            Path file = app.resolve(relative).normalize().toRealPath();
            if (!file.startsWith(app) || !Files.isRegularFile(file)) {
                return null;
            }

            return WorkspaceResponseSnapshot.create(output -> {
                if (file.toString().endsWith(".html")) {
                    output.write(previewHtml(file, resourcePath));
                } else {
                    Files.copy(file, output);
                }
            });
        } catch (IOException | InvalidPathException error) {
            return null;
        }
    }

    private byte[] previewHtml(Path file, String resourcePath) throws IOException {
        String html = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        int depth = (int) resourcePath.chars().filter(character -> character == '/').count();
        String script = "<script defer src=\"" + "../".repeat(depth) + EDITOR_SCRIPT + "\"></script>";

        // 在 base 标签之前解析脚本地址，使相对路径沿用浏览器看到的 API 前缀。
        var start = HTML_START.matcher(html);
        int offset = start.lookingAt() ? start.end() : 0;
        String preview = html.substring(0, offset) + script + html.substring(offset);
        return preview.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 根据文件扩展名返回带字符编码的 Content-Type
     */
    private String getContentTypeWithCharset(String filePath) {
        if (filePath.endsWith(".html")) return "text/html; charset=UTF-8";
        if (filePath.endsWith(".css")) return "text/css; charset=UTF-8";
        if (filePath.endsWith(".js")) return "application/javascript; charset=UTF-8";
        if (filePath.endsWith(".png")) return "image/png";
        if (filePath.endsWith(".jpg")) return "image/jpeg";
        return "application/octet-stream";
    }
}

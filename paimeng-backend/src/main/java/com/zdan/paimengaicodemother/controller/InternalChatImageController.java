package com.zdan.paimengaicodemother.controller;

import com.zdan.paimengaicodemother.agent.AgentServiceProperties;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator.SignedImage;
import com.zdan.paimengaicodemother.task.WorkspaceConflict;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Slf4j
@RestController
@RequestMapping("/internal/v1/apps/{appId}/tasks/{taskId}")
public class InternalChatImageController {
    private static final String TOKEN_HEADER = "X-Internal-Token";

    private final GenerationTaskCoordinator tasks;
    private final String internalToken;

    public InternalChatImageController(GenerationTaskCoordinator tasks, AgentServiceProperties properties) {
        this.tasks = tasks;
        this.internalToken = properties.internalToken();
    }

    @PostMapping("/authorize-execution")
    public ResponseEntity<Void> authorizeExecution(@PathVariable long appId, @PathVariable UUID taskId,
            @RequestHeader(name = TOKEN_HEADER, required = false) String token, @RequestBody ExecutionRequest body) {
        if (!authorized(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        try {
            tasks.authorizeExecution(appId, taskId, body.executionToken());
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        } catch (DataAccessException | IllegalStateException error) {
            log.warn("暂时无法校验执行租约，taskId={}，{}", taskId, error.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
    }

    @PostMapping("/image-attachments/sign")
    public ResponseEntity<SignResponse> sign(@PathVariable long appId, @PathVariable UUID taskId,
            @RequestHeader(name = TOKEN_HEADER, required = false) String token, @RequestBody SignRequest body) {
        if (!authorized(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new SignResponse(tasks.signImages(appId, taskId, body.executionToken(), body.imageIds())));
    }

    @PostMapping("/image-attachments/{imageId}/reserve-public")
    public ResponseEntity<ReserveResponse> reserve(@PathVariable long appId, @PathVariable UUID taskId,
            @PathVariable long imageId, @RequestHeader(name = TOKEN_HEADER, required = false) String token,
            @RequestBody ReserveRequest body) {
        if (!authorized(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new ReserveResponse(tasks.reserveImage(appId, taskId, imageId, body.executionToken())));
    }

    @PostMapping("/workspace/validation/start")
    public ResponseEntity<Void> startValidation(@PathVariable long appId, @PathVariable UUID taskId,
            @RequestHeader(name = TOKEN_HEADER, required = false) String token, @RequestBody ValidationStart body) {
        if (!authorized(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        tasks.startValidation(appId, taskId, body.executionToken(), body.buildId());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/workspace/validation/complete")
    public ResponseEntity<Void> completeValidation(@PathVariable long appId, @PathVariable UUID taskId,
            @RequestHeader(name = TOKEN_HEADER, required = false) String token, @RequestBody ValidationComplete body) {
        if (!authorized(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        tasks.completeValidation(appId, taskId, body.executionToken(), body.buildId(), body.treeOid(),
                body.artifactDigest());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/workspace/assets/preflight")
    public ResponseEntity<Void> preflightAssets(@PathVariable long appId, @PathVariable UUID taskId,
            @RequestHeader(name = TOKEN_HEADER, required = false) String token, @RequestBody ExecutionRequest body) {
        if (!authorized(token)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        tasks.preflightAssets(appId, taskId, body.executionToken());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @ExceptionHandler(WorkspaceConflict.class)
    ResponseEntity<Map<String, String>> workspaceConflict(WorkspaceConflict error) {
        return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
                .body(Map.of("message", error.getMessage(), "reasonCode", error.reasonCode()));
    }

    private boolean authorized(String token) {
        return internalToken != null && !internalToken.isBlank() && token != null && !token.isBlank()
                && MessageDigest.isEqual(internalToken.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8));
    }

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<Void> taskError(BusinessException error) {
        int code = error.getCode();
        if (code == ErrorCode.PARAMS_ERROR.getCode()) {
            return ResponseEntity.badRequest().build();
        }
        if (code == ErrorCode.NO_AUTH_ERROR.getCode()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Void> invalidBody(HttpServletRequest request) {
        return ResponseEntity.status(authorized(request.getHeader(TOKEN_HEADER))
                ? HttpStatus.BAD_REQUEST : HttpStatus.UNAUTHORIZED).build();
    }

    public record ExecutionRequest(String executionToken) {
    }

    public record ValidationStart(String executionToken, String buildId) {
    }

    public record ValidationComplete(String executionToken, String buildId, String treeOid, String artifactDigest) {
    }

    public record SignRequest(String executionToken, List<Long> imageIds) {
    }

    public record SignResponse(List<SignedImage> images) {
    }

    public record ReserveRequest(String executionToken) {
    }

    public record ReserveResponse(String publicUrl) {
    }
}

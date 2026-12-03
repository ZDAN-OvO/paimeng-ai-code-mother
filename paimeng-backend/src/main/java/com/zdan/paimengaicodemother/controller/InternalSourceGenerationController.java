package com.zdan.paimengaicodemother.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.zdan.paimengaicodemother.agent.AgentServiceProperties;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.AgentException;
import com.zdan.paimengaicodemother.annotation.AuthCheck;
import com.zdan.paimengaicodemother.constant.UserConstant;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.source.generation.SourceOperationException;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator;
import jakarta.servlet.http.HttpServletRequest;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InternalSourceGenerationController {
    private static final String INTERNAL_HEADER = "X-Internal-Token";
    private static final String EXECUTION_HEADER = "X-Task-Execution-Token";
    private final GenerationTaskCoordinator tasks;
    private final byte[] expected;

    public InternalSourceGenerationController(GenerationTaskCoordinator tasks, AgentServiceProperties properties) {
        this.tasks = tasks;
        String token = properties.internalToken();
        this.expected = token == null || token.isBlank() ? null : token.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/internal/v1/source/apps/{appId}/tasks/{taskId}/{action}")
    public ResponseEntity<?> run(@PathVariable long appId, @PathVariable UUID taskId, @PathVariable String action,
                                 @RequestHeader(name = INTERNAL_HEADER, required = false) String internal,
                                 @RequestHeader(name = EXECUTION_HEADER, required = false) String execution,
                                 @RequestBody JsonNode body) {
        if (!authorized(internal)) {
            return error(401, "INTERNAL_AUTH_REQUIRED");
        }
        var result = tasks.sourceOperation(appId, taskId, execution, action, body);
        if ("build-result".equals(action)) {
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    @PostMapping("/internal/v1/source/maintenance/apps/{appId}/tasks/{taskId}/repair-status")
    public ResponseEntity<?> repairStatus(@PathVariable long appId, @PathVariable UUID taskId,
                                          @RequestHeader(name = INTERNAL_HEADER, required = false) String internal) {
        return authorized(internal) ? ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(tasks.sourceRepairStatus(appId, taskId)) : error(401, "INTERNAL_AUTH_REQUIRED");
    }

    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    @PostMapping("/internal/v1/source/maintenance/apps/{appId}/tasks/{taskId}/repair")
    public ResponseEntity<?> repair(@PathVariable long appId, @PathVariable UUID taskId,
                                    @RequestHeader(name = INTERNAL_HEADER, required = false) String internal,
                                    @RequestBody JsonNode body) {
        return authorized(internal) ? ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(tasks.repairSource(appId, taskId, body)) : error(401, "INTERNAL_AUTH_REQUIRED");
    }

    @ExceptionHandler(SourceOperationException.class)
    ResponseEntity<?> sourceError(SourceOperationException error) {
        return error(error.status(), error.code());
    }

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<?> taskError(BusinessException error) {
        if (error.getCode() == ErrorCode.NO_AUTH_ERROR.getCode()) {
            return error(403, "SOURCE_EXECUTION_EXPIRED");
        }
        if (error.getCode() == ErrorCode.PARAMS_ERROR.getCode()) {
            return error(400, "INVALID_SOURCE_REQUEST");
        }
        return error(503, "SOURCE_WORKSPACE_UNAVAILABLE");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> invalidArgument() {
        return error(422, "INVALID_SOURCE_PATH_OR_VALUE");
    }

    @ExceptionHandler({DataAccessException.class, UncheckedIOException.class, AgentException.class, IllegalStateException.class})
    ResponseEntity<?> temporarilyUnavailable() {
        return error(503, "SOURCE_WORKSPACE_UNAVAILABLE");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> invalidBody(HttpServletRequest request) {
        return authorized(request.getHeader(INTERNAL_HEADER))
                ? error(400, "INVALID_SOURCE_REQUEST") : error(401, "INTERNAL_AUTH_REQUIRED");
    }

    private boolean authorized(String token) {
        return expected != null && token != null && MessageDigest.isEqual(expected, token.getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseEntity<Map<String, String>> error(int status, String code) {
        return ResponseEntity.status(HttpStatus.valueOf(status)).cacheControl(CacheControl.noStore())
                .body(Map.of("code", code));
    }
}

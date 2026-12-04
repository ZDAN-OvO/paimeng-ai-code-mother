package com.zdan.paimengaicodemother.controller;

import cn.hutool.core.bean.BeanUtil;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import com.zdan.paimengaicodemother.annotation.AuthCheck;
import com.zdan.paimengaicodemother.common.BaseResponse;
import com.zdan.paimengaicodemother.common.DeleteRequest;
import com.zdan.paimengaicodemother.common.ResultUtils;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.constant.AppConstant;
import com.zdan.paimengaicodemother.constant.UserConstant;
import com.zdan.paimengaicodemother.cutover.CutoverWrite;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.exception.ThrowUtils;
import com.zdan.paimengaicodemother.model.dto.app.*;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.model.vo.AppVO;
import com.zdan.paimengaicodemother.service.AppService;
import com.zdan.paimengaicodemother.service.ProjectDownloadService;
import com.zdan.paimengaicodemother.service.UserService;
import com.zdan.paimengaicodemother.source.state.VersionedAppOperations;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.AppStatus;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Confirmation;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.ConfirmRequest;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Publication;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.PublishRequest;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.RevokeLegacyPreviewRequest;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator.Cancellation;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator.Submission;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator.SubmitRequest;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator.Summary;
import com.zdan.paimengaicodemother.task.TaskEventSubscriptions;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 应用 控制层。
 *
 * @author LXH
 */
@RestController
@RequestMapping("/app")
public class AppController {

    private final AppService appService;
    private final UserService userService;
    private final ProjectDownloadService projectDownloadService;
    private final WorkspaceProperties workspaceProperties;
    private final GenerationTaskCoordinator tasks;
    private final TaskEventSubscriptions subscriptions;

    @Autowired(required = false)
    private VersionedAppOperations versionedApps;

    public AppController(AppService appService,
                         UserService userService,
                         ProjectDownloadService projectDownloadService,
                         WorkspaceProperties workspaceProperties,
                         GenerationTaskCoordinator tasks,
                         TaskEventSubscriptions subscriptions) {
        this.appService = appService;
        this.userService = userService;
        this.projectDownloadService = projectDownloadService;
        this.workspaceProperties = workspaceProperties;
        this.tasks = tasks;
        this.subscriptions = subscriptions;
    }

    /**
     * 下载应用代码
     *
     * @param appId    应用ID
     * @param request  请求
     * @param response 响应
     */
    @GetMapping("/download/{appId}")
    public void downloadAppCode(@PathVariable Long appId,
                                HttpServletRequest request,
                                HttpServletResponse response) {

        // 1. 基础校验
        ThrowUtils.throwIf(appId == null || appId <= 0, ErrorCode.PARAMS_ERROR, "应用ID无效");

        // 2. 查询应用信息
        App app = appService.getById(appId);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR, "应用不存在");

        // 3. 权限检验：只有应用创建者可以下载代码
        User loginUser = userService.getLoginUser(request);
        if (!app.getUserId().equals(loginUser.getId())) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR, "无权限下载该应用代码");
        }
        if (Boolean.TRUE.equals(app.getSourceVersioned())) {
            requireVersionedOperations().download(appId, loginUser.getId(), response);
            return;
        }

        // 4. 构建应用代码目录路径（生成目录，非部署目录）
        String codeGenType = app.getCodeGenType();
        String sourceDirName = codeGenType + "_" + appId;
        String sourceDirPath = workspaceProperties.getCodeOutputRootDir().resolve(sourceDirName).toString();

        // 生成下载文件名（不建议添加中文内容）
        String downloadFileName = String.valueOf(appId);

        // 7. 调用通用下载服务
        projectDownloadService.downloadProjectAsZip(appId, sourceDirPath, downloadFileName, response);
    }

    /**
     * 应用部署
     *
     * @param appDeployRequest 部署请求
     * @param request          请求
     * @return 部署 URL 或要求确认预览版本的状态
     */
    @PostMapping("/deploy")
    public BaseResponse<?> deployApp(@RequestBody AppDeployRequest appDeployRequest, HttpServletRequest request) {
        ThrowUtils.throwIf(appDeployRequest == null, ErrorCode.PARAMS_ERROR);
        Long appId = appDeployRequest.getAppId();
        ThrowUtils.throwIf(appId == null || appId <= 0, ErrorCode.PARAMS_ERROR, "应用 ID 不能为空");
        // 获取当前登录用户
        User loginUser = userService.getLoginUser(request);
        // 调用服务部署应用
        try {
            return ResultUtils.success(appService.deployApp(appId, loginUser, request.getServerName()));
        } catch (BusinessException error) {
            if (error.getCode() != VersionedAppOperations.CONFIRMATION_REQUIRED_CODE) {
                throw error;
            }
            return new BaseResponse<>(error.getCode(), Map.of("status", "CONFIRMATION_REQUIRED"), error.getMessage());
        }
    }

    @GetMapping("/source/status")
    public BaseResponse<AppStatus> sourceStatus(@RequestParam String appId, HttpServletRequest request,
                                                HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
        long id = parseAppId(appId);
        long userId = userService.getLoginUser(request).getId();
        App app = appService.getById(id);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR);
        ThrowUtils.throwIf(!app.getUserId().equals(userId), ErrorCode.NO_AUTH_ERROR);
        if (!Boolean.TRUE.equals(app.getSourceVersioned())) {
            return ResultUtils.success(new AppStatus(Long.toString(id), false, null, null));
        }
        return ResultUtils.success(requireVersionedOperations().status(id, userId));
    }

    @PostMapping("/source/legacy-preview/revoke")
    public BaseResponse<Boolean> revokeLegacyPreview(@RequestBody RevokeLegacyPreviewRequest body,
                                                     HttpServletRequest request) {
        ThrowUtils.throwIf(body == null, ErrorCode.PARAMS_ERROR);
        long id = parseAppId(body.appId());
        long ownerId = userService.getLoginUser(request).getId();
        return ResultUtils.success(requireVersionedOperations().revokeLegacyPreview(id, ownerId));
    }

    @PostMapping("/deploy/confirm")
    public BaseResponse<Confirmation> confirmDeployment(@RequestBody ConfirmRequest body, HttpServletRequest request) {
        ThrowUtils.throwIf(body == null || body.artifactId() == null, ErrorCode.PARAMS_ERROR, "缺少预览产物标识");
        long id = parseAppId(body.appId());
        long userId = userService.getLoginUser(request).getId();
        return ResultUtils.success(requireVersionedOperations().confirm(id, userId, body.artifactId()));
    }

    @PostMapping("/deploy/publish")
    public BaseResponse<Publication> publishDeployment(@RequestBody PublishRequest body, HttpServletRequest request) {
        ThrowUtils.throwIf(body == null || body.confirmationToken() == null || body.confirmationToken().isBlank(),
                ErrorCode.PARAMS_ERROR, "缺少部署确认凭证");
        long id = parseAppId(body.appId());
        long userId = userService.getLoginUser(request).getId();
        return ResultUtils.success(requireVersionedOperations().publish(
                id, userId, body.confirmationToken(), request.getServerName()));
    }

    private static long parseAppId(String appId) {
        try {
            long id = Long.parseLong(appId);
            ThrowUtils.throwIf(id <= 0, ErrorCode.PARAMS_ERROR, "应用 ID 无效");
            return id;
        } catch (NumberFormatException error) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "应用 ID 无效");
        }
    }

    private VersionedAppOperations requireVersionedOperations() {
        ThrowUtils.throwIf(versionedApps == null, ErrorCode.OPERATION_ERROR, "版本化源码处理器未配置");
        return versionedApps;
    }

    @PostMapping("/chat/tasks")
    public BaseResponse<Submission> submitTask(@RequestBody SubmitRequest body, HttpServletRequest request) {
        long userId = userService.getLoginUser(request).getId();
        return ResultUtils.success(submitGeneration(body, userId));
    }

    private Submission submitGeneration(SubmitRequest body, long userId) {
        ThrowUtils.throwIf(body == null || body.appId() == null || body.appId() <= 0,
                ErrorCode.PARAMS_ERROR, "应用 ID 无效");
        return requireVersionedOperations().submit(body, userId);
    }

    @PostMapping("/chat/tasks/{taskId}/cancel")
    @CutoverWrite
    public BaseResponse<Cancellation> cancelTask(@PathVariable UUID taskId, HttpServletRequest request) {
        return ResultUtils.success(tasks.cancel(taskId, userService.getLoginUser(request)));
    }

    @GetMapping("/chat/tasks/active")
    public BaseResponse<Summary> activeTask(@RequestParam Long appId, HttpServletRequest request) {
        long userId = userService.getLoginUser(request).getId();
        return ResultUtils.success(tasks.active(appId, userId));
    }

    @GetMapping(value = "/chat/tasks/{taskId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> taskEvents(
            @PathVariable UUID taskId,
            @RequestHeader(name = "Last-Event-ID", required = false) String headerCursor,
            @RequestParam(required = false) String lastEventId,
            HttpServletRequest request) {
        try {
            User loginUser = userService.getLoginUser(request);
            return ResponseEntity.ok(subscriptions.subscribe(
                    taskId, loginUser.getId(), loginUser.getCredentialVersion(),
                    headerCursor == null ? lastEventId : headerCursor, false));
        } catch (BusinessException error) {
            int code = error.getCode();
            if (code == ErrorCode.NOT_LOGIN_ERROR.getCode()) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
            }
            if (code == ErrorCode.NO_AUTH_ERROR.getCode() || code == ErrorCode.FORBIDDEN_ERROR.getCode()) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
            }
            if (code == ErrorCode.NOT_FOUND_ERROR.getCode()) {
                return ResponseEntity.notFound().build();
            }
            throw error;
        }
    }

    @GetMapping(value = "/chat/gen/code", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatToGenCode(@RequestParam Long appId,
                                    @RequestParam String message,
                                    HttpServletRequest request) {
        User loginUser = userService.getLoginUser(request);
        Submission submitted = submitGeneration(
                new SubmitRequest(appId, message, "legacy:" + UUID.randomUUID(), List.of()), loginUser.getId());
        return subscriptions.subscribe(submitted.taskId(), loginUser.getId(), loginUser.getCredentialVersion(),
                null, true);
    }

    /**
     * 创建应用
     *
     * @param appAddRequest 创建应用请求
     * @param request       请求
     * @return 应用 id
     */
    @PostMapping("/add")
    public BaseResponse<Long> addApp(@RequestBody AppAddRequest appAddRequest, HttpServletRequest request) {
        ThrowUtils.throwIf(appAddRequest == null, ErrorCode.PARAMS_ERROR);
        // 获取当前登录用户
        User loginUser = userService.getLoginUser(request);
        // 创建应用
        Long appId = appService.createApp(appAddRequest, loginUser);
        return ResultUtils.success(appId);
    }

    /**
     * 更新应用（用户只能更新自己的应用名称）
     *
     * @param appUpdateRequest 更新请求
     * @param request          请求
     * @return 更新结果
     */
    @PostMapping("/update")
    @CutoverWrite
    public BaseResponse<Boolean> updateApp(@RequestBody AppUpdateRequest appUpdateRequest, HttpServletRequest request) {
        if (appUpdateRequest == null || appUpdateRequest.getId() == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        User loginUser = userService.getLoginUser(request);
        long id = appUpdateRequest.getId();
        // 判断是否存在
        App oldApp = appService.getById(id);
        ThrowUtils.throwIf(oldApp == null, ErrorCode.NOT_FOUND_ERROR);
        // 仅本人可更新
        if (!oldApp.getUserId().equals(loginUser.getId())) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR);
        }
        App app = new App();
        app.setId(id);
        app.setAppName(appUpdateRequest.getAppName());
        // 设置编辑时间
        app.setEditTime(LocalDateTime.now());
        boolean result = appService.updateById(app);
        ThrowUtils.throwIf(!result, ErrorCode.OPERATION_ERROR);
        return ResultUtils.success(true);
    }

    /**
     * 删除应用（用户只能删除自己的应用）
     *
     * @param deleteRequest 删除请求
     * @param request       请求
     * @return 删除结果
     */
    @PostMapping("/delete")
    public BaseResponse<Boolean> deleteApp(@RequestBody DeleteRequest deleteRequest, HttpServletRequest request) {
        if (deleteRequest == null || deleteRequest.getId() <= 0) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        User loginUser = userService.getLoginUser(request);
        long id = deleteRequest.getId();
        // 判断是否存在
        App oldApp = appService.getById(id);
        ThrowUtils.throwIf(oldApp == null, ErrorCode.NOT_FOUND_ERROR);
        // 仅本人或管理员可删除
        if (!oldApp.getUserId().equals(loginUser.getId()) && !UserConstant.ADMIN_ROLE.equals(loginUser.getUserRole())) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR);
        }
        boolean result = appService.removeById(id);
        return ResultUtils.success(result);
    }

    /**
     * 根据 id 获取应用详情
     *
     * @param id 应用 id
     * @return 应用详情
     */
    @GetMapping("/get/vo")
    public BaseResponse<AppVO> getAppVOById(long id) {
        ThrowUtils.throwIf(id <= 0, ErrorCode.PARAMS_ERROR);
        // 查询数据库
        App app = appService.getById(id);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR);
        // 获取封装类（包含用户信息）
        return ResultUtils.success(appService.getAppVO(app));
    }

    /**
     * 分页获取当前用户创建的应用列表
     *
     * @param appQueryRequest 查询请求
     * @param request         请求
     * @return 应用列表
     */
    @PostMapping("/my/list/page/vo")
    public BaseResponse<Page<AppVO>> listMyAppVOByPage(@RequestBody AppQueryRequest appQueryRequest,
                                                       HttpServletRequest request) {
        ThrowUtils.throwIf(appQueryRequest == null, ErrorCode.PARAMS_ERROR);
        User loginUser = userService.getLoginUser(request);

        // 限制每页最多 20 个
        long pageSize = appQueryRequest.getPageSize();
        ThrowUtils.throwIf(pageSize > 20, ErrorCode.PARAMS_ERROR, "每页最多查询 20 个应用");
        long pageNum = appQueryRequest.getPageNum();

        // 只查询当前用户的应用
        appQueryRequest.setUserId(loginUser.getId());
        QueryWrapper queryWrapper = appService.getQueryWrapper(appQueryRequest);
        Page<App> appPage = appService.page(Page.of(pageNum, pageSize), queryWrapper);

        // 数据封装
        Page<AppVO> appVOPage = new Page<>(pageNum, pageSize, appPage.getTotalRow());
        List<AppVO> appVOList = appService.getAppVOList(appPage.getRecords());
        appVOPage.setRecords(appVOList);

        return ResultUtils.success(appVOPage);
    }

    /**
     * 分页获取精选应用列表
     *
     * @param appQueryRequest 查询请求
     * @return 精选应用列表
     */
    @PostMapping("/good/list/page/vo")
    @Cacheable(
            value = "good_app_page", // 缓存空间（key 的前缀）
            key = "T(com.zdan.paimengaicodemother.utils.CacheKeyUtils).generateKey(#appQueryRequest)", // 空间下的键名
            condition = "#appQueryRequest.pageNum <= 10" // 触发查询缓存的条件（缓存如果未命中就执行方法之后将返回值缓存，这个注解本质是 aop 切面）
    )
    public BaseResponse<Page<AppVO>> listGoodAppVOByPage(@RequestBody AppQueryRequest appQueryRequest) {
        ThrowUtils.throwIf(appQueryRequest == null, ErrorCode.PARAMS_ERROR);
        // 限制每页最多 20 个
        long pageSize = appQueryRequest.getPageSize();
        ThrowUtils.throwIf(pageSize > 20, ErrorCode.PARAMS_ERROR, "每页最多查询 20 个应用");
        long pageNum = appQueryRequest.getPageNum();

        // 只查询精选的应用
        appQueryRequest.setPriority(AppConstant.GOOD_APP_PRIORITY);
        QueryWrapper queryWrapper = appService.getQueryWrapper(appQueryRequest);
        // 分页查询
        Page<App> appPage = appService.page(Page.of(pageNum, pageSize), queryWrapper);

        // 数据封装
        Page<AppVO> appVOPage = new Page<>(pageNum, pageSize, appPage.getTotalRow());
        List<AppVO> appVOList = appService.getAppVOList(appPage.getRecords());
        appVOPage.setRecords(appVOList);

        return ResultUtils.success(appVOPage);
    }

    /**
     * 管理员删除应用
     *
     * @param deleteRequest 删除请求
     * @return 删除结果
     */
    @PostMapping("/admin/delete")
    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    public BaseResponse<Boolean> deleteAppByAdmin(@RequestBody DeleteRequest deleteRequest) {
        if (deleteRequest == null || deleteRequest.getId() <= 0) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        long id = deleteRequest.getId();
        // 判断是否存在
        App oldApp = appService.getById(id);
        ThrowUtils.throwIf(oldApp == null, ErrorCode.NOT_FOUND_ERROR);
        boolean result = appService.removeById(id);
        return ResultUtils.success(result);
    }

    /**
     * 管理员更新应用
     *
     * @param appAdminUpdateRequest 更新请求
     * @return 更新结果
     */
    @PostMapping("/admin/update")
    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    @CutoverWrite
    public BaseResponse<Boolean> updateAppByAdmin(@RequestBody AppAdminUpdateRequest appAdminUpdateRequest) {
        if (appAdminUpdateRequest == null || appAdminUpdateRequest.getId() == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR);
        }
        long id = appAdminUpdateRequest.getId();
        // 判断是否存在
        App oldApp = appService.getById(id);
        ThrowUtils.throwIf(oldApp == null, ErrorCode.NOT_FOUND_ERROR);
        App app = new App();
        BeanUtil.copyProperties(appAdminUpdateRequest, app);
        // 设置编辑时间
        app.setEditTime(LocalDateTime.now());
        boolean result = appService.updateById(app);
        ThrowUtils.throwIf(!result, ErrorCode.OPERATION_ERROR);
        return ResultUtils.success(true);
    }

    /**
     * 管理员分页获取应用列表
     *
     * @param appQueryRequest 查询请求
     * @return 应用列表
     */
    @PostMapping("/admin/list/page/vo")
    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    public BaseResponse<Page<AppVO>> listAppVOByPageByAdmin(@RequestBody AppQueryRequest appQueryRequest) {
        ThrowUtils.throwIf(appQueryRequest == null, ErrorCode.PARAMS_ERROR);
        long pageNum = appQueryRequest.getPageNum();
        long pageSize = appQueryRequest.getPageSize();
        QueryWrapper queryWrapper = appService.getQueryWrapper(appQueryRequest);
        Page<App> appPage = appService.page(Page.of(pageNum, pageSize), queryWrapper);

        // 数据封装
        Page<AppVO> appVOPage = new Page<>(pageNum, pageSize, appPage.getTotalRow());
        List<AppVO> appVOList = appService.getAppVOList(appPage.getRecords());
        appVOPage.setRecords(appVOList);

        return ResultUtils.success(appVOPage);
    }

    /**
     * 管理员根据 id 获取应用详情
     *
     * @param id 应用 id
     * @return 应用详情
     */
    @GetMapping("/admin/get/vo")
    @AuthCheck(mustRole = UserConstant.ADMIN_ROLE)
    public BaseResponse<AppVO> getAppVOByIdByAdmin(long id) {
        ThrowUtils.throwIf(id <= 0, ErrorCode.PARAMS_ERROR);
        // 查询数据库
        App app = appService.getById(id);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR);
        // 获取封装类
        return ResultUtils.success(appService.getAppVO(app));
    }
}

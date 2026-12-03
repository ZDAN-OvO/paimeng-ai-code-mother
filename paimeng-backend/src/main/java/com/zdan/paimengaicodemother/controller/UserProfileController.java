package com.zdan.paimengaicodemother.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.zdan.paimengaicodemother.common.BaseResponse;
import com.zdan.paimengaicodemother.common.ResultUtils;
import com.zdan.paimengaicodemother.cutover.CutoverWrite;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.model.vo.LoginUserVO;
import com.zdan.paimengaicodemother.service.ProfileService;
import com.zdan.paimengaicodemother.service.UserProfileMemoryService;
import com.zdan.paimengaicodemother.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/user")
public class UserProfileController {
    private final UserService users;
    private final ProfileService profiles;
    private final UserProfileMemoryService memory;

    public UserProfileController(UserService users, ProfileService profiles, UserProfileMemoryService memory) {
        this.users = users;
        this.profiles = profiles;
        this.memory = memory;
    }

    @GetMapping("/profile/memory")
    public BaseResponse<UserProfileMemoryService.Memories> readMemory(
            HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        long userId = users.getLoginUser(request).getId();
        return ResultUtils.success(memory.read(userId));
    }

    @CutoverWrite
    @PutMapping(value = "/profile/memory/{region}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public BaseResponse<UserProfileMemoryService.SavedMemory> saveMemory(
            @PathVariable("region") String region,
            @RequestBody(required = false) JsonNode body,
            HttpServletRequest request, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        long userId = users.getLoginUser(request).getId();
        if (body == null || !body.isObject()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请选择一段记忆并填写内容和版本");
        }
        return ResultUtils.success(
                memory.save(userId, region, body.path("text").textValue(), body.path("baseVersion").textValue()));
    }

    @CutoverWrite
    @PostMapping(value = "/profile", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public BaseResponse<LoginUserVO> save(
            @RequestParam(value = "userName", required = false) String userName,
            @RequestParam(value = "avatarMode", required = false) String avatarMode,
            @RequestParam(value = "file", required = false) List<MultipartFile> files,
            HttpServletRequest request) {
        long userId = users.getLoginUser(request).getId();
        if (files != null && files.size() > 1) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "只能上传一张头像");
        }
        MultipartFile file = files == null || files.isEmpty() ? null : files.getFirst();
        return ResultUtils.success(profiles.save(userId, userName, avatarMode, file));
    }
}

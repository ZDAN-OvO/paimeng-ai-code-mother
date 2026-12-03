package com.zdan.paimengaicodemother.controller;

import com.zdan.paimengaicodemother.cutover.WriteAdmissionAspect;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.exception.GlobalExceptionHandler;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.model.vo.LoginUserVO;
import com.zdan.paimengaicodemother.service.ProfileService;
import com.zdan.paimengaicodemother.service.UserProfileMemoryService;
import com.zdan.paimengaicodemother.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class UserProfileControllerTest {
    private static final List<String> BARRIER_KEYS = List.of("profile-test:writes");
    private static final String MEMORY_URL = "/api/user/profile/memory";
    private static final String OPERATION = "UserProfileController.save";

    private final UserService users = mock(UserService.class);
    private final ProfileService profiles = mock(ProfileService.class);
    private final UserProfileMemoryService memory = mock(UserProfileMemoryService.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private MockMvc mvc;

    @BeforeEach
    void configure() {
        var factory = new AspectJProxyFactory(new UserProfileController(users, profiles, memory));
        factory.setProxyTargetClass(true);
        factory.addAspect(new WriteAdmissionAspect(new WriteBarrier(redis, "profile-test")));
        UserProfileController controller = factory.getProxy();
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        stubAdmission("ok");
        stubMemoryAdmission("ok");
    }

    @Test
    void rejectsRequestsWithoutALogin() throws Exception {
        when(users.getLoginUser(any(HttpServletRequest.class)))
                .thenThrow(new BusinessException(ErrorCode.NOT_LOGIN_ERROR));

        mvc.perform(multipart("/api/user/profile").contextPath("/api")
                        .param("id", "99").param("avatarMode", "KEEP").param("userName", "派蒙"))
                .andExpect(jsonPath("$.code").value(ErrorCode.NOT_LOGIN_ERROR.getCode()));
        verifyNoInteractions(profiles);
    }

    @Test
    void savesAsTheLoginUserAndIgnoresUnboundFields() throws Exception {
        var user = User.builder().id(42L).build();
        var saved = new LoginUserVO();
        saved.setId(42L);
        saved.setUserName("派蒙");
        saved.setUserRole("user");
        when(users.getLoginUser(any(HttpServletRequest.class))).thenReturn(user);
        when(profiles.save(42, "派蒙", "KEEP", null)).thenReturn(saved);

        mvc.perform(multipart("/api/user/profile").contextPath("/api")
                        .param("id", "99").param("userId", "99").param("userRole", "admin")
                        .param("userAvatar", "https://example.test/forged.png")
                        .param("avatarMode", "KEEP").param("userName", "派蒙"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(42))
                .andExpect(jsonPath("$.data.userName").value("派蒙"))
                .andExpect(jsonPath("$.data.userRole").value("user"))
                .andExpect(jsonPath("$.data.userAvatar").doesNotExist());

        var ordered = inOrder(redis, users, profiles);
        ordered.verify(redis).execute(ArgumentMatchers.<RedisScript<String>>any(), eq(BARRIER_KEYS),
                eq("begin"), anyString(), eq(OPERATION), eq(""));
        ordered.verify(users).getLoginUser(any(HttpServletRequest.class));
        ordered.verify(profiles).save(42, "派蒙", "KEEP", null);
        ordered.verify(redis).execute(ArgumentMatchers.<RedisScript<String>>any(), eq(BARRIER_KEYS),
                eq("complete"), anyString(), eq(""));
    }

    @Test
    void rejectsMultipleFileParts() throws Exception {
        when(users.getLoginUser(any(HttpServletRequest.class))).thenReturn(User.builder().id(42L).build());
        var file = new MockMultipartFile("file", "avatar.png", "image/png", new byte[]{1});

        mvc.perform(multipart("/api/user/profile").file(file).file(file).contextPath("/api")
                        .param("avatarMode", "UPLOAD").param("userName", "派蒙"))
                .andExpect(jsonPath("$.code").value(ErrorCode.PARAMS_ERROR.getCode()));
        verifyNoInteractions(profiles);
    }

    @Test
    void rejectsPausedWritesBeforeLoginLookupOrUpload() throws Exception {
        stubAdmission("closed");
        var file = new MockMultipartFile("file", "avatar.png", "image/png", new byte[]{1});

        mvc.perform(multipart("/api/user/profile").file(file).contextPath("/api")
                        .param("avatarMode", "UPLOAD").param("userName", "派蒙"))
                .andExpect(jsonPath("$.code").value(ErrorCode.OPERATION_ERROR.getCode()))
                .andExpect(jsonPath("$.message").value("正在停写维护，请稍后重试"));
        verifyNoInteractions(users, profiles);
    }

    @Test
    void memoryEndpointsUseLoginIdentityAndReturnStringVersions() throws Exception {
        when(users.getLoginUser(any(HttpServletRequest.class))).thenReturn(User.builder().id(42L).build());
        when(memory.read(42)).thenReturn(new UserProfileMemoryService.Memories(
                new UserProfileMemoryService.Document("初始偏好", "9007199254740993"),
                new UserProfileMemoryService.Document("", "0")));
        when(memory.save(42, "userPortrait", "新画像", "0"))
                .thenReturn(new UserProfileMemoryService.SavedMemory("新画像", "1", false));

        mvc.perform(get(MEMORY_URL).contextPath("/api").param("userId", "99"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.userPreference.version").isString())
                .andExpect(jsonPath("$.data.userPreference.version").value("9007199254740993"));
        mvc.perform(put(MEMORY_URL + "/userPortrait").contextPath("/api")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text":"新画像","baseVersion":"0","userId":99}
                                """))
                .andExpect(jsonPath("$.data.overwritten").value(false))
                .andExpect(jsonPath("$.data.version").isString());
    }

    @Test
    void memoryReadAndWriteRequireLogin() throws Exception {
        when(users.getLoginUser(any(HttpServletRequest.class)))
                .thenThrow(new BusinessException(ErrorCode.NOT_LOGIN_ERROR));

        mvc.perform(get(MEMORY_URL).contextPath("/api"))
                .andExpect(jsonPath("$.code").value(ErrorCode.NOT_LOGIN_ERROR.getCode()));
        mvc.perform(put(MEMORY_URL + "/userPreference").contextPath("/api")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(jsonPath("$.code").value(ErrorCode.NOT_LOGIN_ERROR.getCode()));
        verifyNoInteractions(memory);
    }

    @Test
    void maintenanceStopsMemoryWritesButAllowsReading() throws Exception {
        when(users.getLoginUser(any(HttpServletRequest.class))).thenReturn(User.builder().id(42L).build());
        var preference = new UserProfileMemoryService.Document("原有偏好", "4");
        when(memory.read(42)).thenReturn(new UserProfileMemoryService.Memories(preference, preference));
        stubMemoryAdmission("closed");

        mvc.perform(get(MEMORY_URL).contextPath("/api"))
                .andExpect(jsonPath("$.data.userPreference.text").value("原有偏好"));
        mvc.perform(put(MEMORY_URL + "/userPreference").contextPath("/api")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(jsonPath("$.code").value(ErrorCode.OPERATION_ERROR.getCode()));
        var ordered = inOrder(redis, memory);
        ordered.verify(memory).read(42);
        ordered.verify(redis).execute(ArgumentMatchers.<RedisScript<String>>any(), eq(BARRIER_KEYS),
                eq("begin"), anyString(), eq("UserProfileController.saveMemory"), eq(""));
        ordered.verifyNoMoreInteractions();
    }

    private void stubMemoryAdmission(String result) {
        when(redis.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(BARRIER_KEYS), eq("begin"),
                anyString(), eq("UserProfileController.saveMemory"), eq(""))).thenReturn(result);
        when(redis.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(BARRIER_KEYS), eq("complete"),
                anyString(), eq(""))).thenReturn("ok");
    }

    private void stubAdmission(String result) {
        when(redis.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(BARRIER_KEYS), eq("begin"),
                anyString(), eq(OPERATION), eq(""))).thenReturn(result);
        when(redis.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(BARRIER_KEYS), eq("complete"),
                anyString(), eq(""))).thenReturn("ok");
    }
}

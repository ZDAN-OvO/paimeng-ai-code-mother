package com.zdan.paimengaicodemother.mapper;

import com.zdan.paimengaicodemother.agent.PythonAgentClient;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.controller.UserController;
import com.zdan.paimengaicodemother.cutover.WriteAdmissionAspect;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.exception.GlobalExceptionHandler;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.service.ScreenshotService;
import com.zdan.paimengaicodemother.service.UserService;
import com.zdan.paimengaicodemother.service.impl.PasswordHashes;
import com.zdan.paimengaicodemother.service.impl.UserServiceImpl;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import com.zdan.paimengaicodemother.task.TaskRedisConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.zdan.paimengaicodemother.constant.UserConstant.USER_LOGIN_STATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

@SpringJUnitConfig(classes = {PostgresRepositoryTest.RepositoryConfiguration.class, TaskRedisConfig.class, WriteBarrier.class},
        initializers = ConfigDataApplicationContextInitializer.class)
@ActiveProfiles("test")
@MockitoBean(types = {ScreenshotService.class, WorkspaceProperties.class, PythonAgentClient.class,
        GenerationTaskCoordinator.class, GenerationTaskStore.class,
        com.zdan.paimengaicodemother.task.WorkspacePublicationService.class})
class UserPasswordPersistenceTest {
    private static final String OLD_PASSWORD = "fixture-original-91";
    private static final String NEW_PASSWORD = "fixture-replacement-43";
    private static final String BARRIER_NAMESPACE = "java-test:user-credential:" + UUID.randomUUID();
    private static final RedisScript<String> BARRIER_SCRIPT =
            RedisScript.of(new ClassPathResource("cutover/write-barrier.lua"), String.class);
    private final List<Long> fixtureIds = new ArrayList<>();

    @Autowired
    private UserService compatible;
    @Autowired
    private UserMapper mapper;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private WriteBarrier barrier;
    @Autowired
    @Qualifier("taskRedisTemplate")
    private StringRedisTemplate redis;

    @DynamicPropertySource
    static void isolateBarrier(DynamicPropertyRegistry registry) {
        registry.add("WRITE_BARRIER_NAMESPACE", () -> BARRIER_NAMESPACE);
    }

    @BeforeEach
    void initializeBarrier() {
        assertThat(barrierCommand("init", UUID.randomUUID().toString())).isEqualTo("ok");
    }

    @AfterEach
    void removeFixtures() {
        fixtureIds.forEach(id -> jdbc.update("DELETE FROM public.\"user\" WHERE id = ?", id));
        redis.delete(BARRIER_NAMESPACE + ":writes");
    }

    @Test
    void migratesLegacyHashThenRevokesOnlyTheChangedAccountsSessionsAndCanRollBackWrites() throws Exception {
        UserService enabled = enabled(mapper);
        String account = register(compatible);
        String anotherAccount = register(enabled);
        MockHttpServletRequest first = login(compatible, account, OLD_PASSWORD);
        long userId = compatible.getLoginUser(first).getId();
        MockHttpServletRequest oldInstance = new MockHttpServletRequest();
        User oldSession = mapper.selectOneById(userId);
        oldSession.setCredentialVersion(null);
        oldInstance.getSession().setAttribute(USER_LOGIN_STATE, oldSession);
        MockHttpServletRequest unrelated = login(enabled, anotherAccount, OLD_PASSWORD);
        assertThat(stored(compatible.getLoginUser(unrelated).getId()).getUserPassword()).startsWith("$argon2id$");
        assertThat(stored(userId).getUserPassword()).isEqualTo(PasswordHashes.legacyHash(OLD_PASSWORD));

        // 旧 SQL 接受带尾部空格的大写 MD5。
        String legacy = PasswordHashes.legacyHash(OLD_PASSWORD).toUpperCase(Locale.ROOT) + " ";
        jdbc.update("UPDATE public.\"user\" SET \"userPassword\" = ? WHERE id = ?", legacy, userId);
        assertThatThrownBy(() -> login(enabled, account, NEW_PASSWORD)).isInstanceOf(BusinessException.class);
        assertThat(stored(userId).getUserPassword()).isEqualTo(legacy);
        MockHttpServletRequest second = login(enabled, account, OLD_PASSWORD);
        assertThat(stored(userId).getUserPassword()).startsWith("$argon2id$");
        assertThat(stored(userId).getCredentialVersion()).isZero();
        assertThat(enabled.getLoginUser(first).getId()).isEqualTo(userId);
        assertThat(enabled.getLoginUser(oldInstance).getId()).isEqualTo(userId);
        assertThat(compatible.getLoginUser(login(compatible, account, OLD_PASSWORD)).getId()).isEqualTo(userId);

        MockMvc mvc = userMvc(enabled);
        changePassword(mvc, second, OLD_PASSWORD, NEW_PASSWORD, NEW_PASSWORD)
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data").value(true));
        assertThat(second.getSession().getAttribute(USER_LOGIN_STATE)).isNull();
        assertThat(stored(userId).getCredentialVersion()).isEqualTo(1L);
        for (MockHttpServletRequest stale : List.of(first, second, oldInstance)) {
            mvc.perform(get("/user/get/login").session((MockHttpSession) stale.getSession()))
                    .andExpect(jsonPath("$.code").value(ErrorCode.NOT_LOGIN_ERROR.getCode()));
            assertThatThrownBy(() -> compatible.getLoginUser(stale)).isInstanceOf(BusinessException.class)
                    .hasMessage(ErrorCode.NOT_LOGIN_ERROR.getMessage());
        }
        assertThatThrownBy(() -> login(compatible, account, OLD_PASSWORD)).isInstanceOf(BusinessException.class);
        assertThat(compatible.getLoginUser(login(compatible, account, NEW_PASSWORD)).getId()).isEqualTo(userId);
        assertThat(compatible.getLoginUser(login(compatible, anotherAccount, OLD_PASSWORD)).getUserAccount())
                .isEqualTo(anotherAccount);
        assertThat(enabled.getLoginUser(unrelated).getUserAccount()).isEqualTo(anotherAccount);
    }

    @Test
    void validationDatabaseFailureAndPausedWritesPreserveThePasswordAndSession() throws Exception {
        String account = register(compatible);
        MockHttpServletRequest first = login(compatible, account, OLD_PASSWORD);
        long id = compatible.getLoginUser(first).getId();
        UserService enabled = enabled(mapper);
        MockMvc mvc = userMvc(enabled);
        changePassword(userMvc(compatible), first, OLD_PASSWORD, NEW_PASSWORD, NEW_PASSWORD)
                .andExpect(jsonPath("$.code").value(ErrorCode.OPERATION_ERROR.getCode()));
        changePassword(mvc, first, NEW_PASSWORD, NEW_PASSWORD, NEW_PASSWORD)
                .andExpect(jsonPath("$.message").value("当前密码错误"));
        changePassword(mvc, first, OLD_PASSWORD, NEW_PASSWORD, "fixture-mismatch-12")
                .andExpect(jsonPath("$.message").value("两次输入的密码不一致"));
        changePassword(mvc, first, OLD_PASSWORD, "short", "short")
                .andExpect(jsonPath("$.message").value("用户密码过短"));
        UserMapper failingMapper = mock(UserMapper.class, delegatesTo(mapper));
        doThrow(new DataAccessResourceFailureException("隔离测试中的写入失败")).when(failingMapper)
                .replaceCredentials(eq(id), anyString(), eq(0L), anyString(), eq(1L));
        changePassword(userMvc(enabled(failingMapper)), first, OLD_PASSWORD, NEW_PASSWORD, NEW_PASSWORD)
                .andExpect(jsonPath("$.code").value(ErrorCode.SYSTEM_ERROR.getCode()));

        String epoch = UUID.randomUUID().toString();
        assertThat(barrierCommand("pause", epoch)).isEqualTo(epoch);
        changePassword(mvc, first, OLD_PASSWORD, NEW_PASSWORD, NEW_PASSWORD)
                .andExpect(jsonPath("$.message").value("正在停写维护，请稍后重试"));
        assertThat(enabled.getLoginUser(login(enabled, account, OLD_PASSWORD)).getId()).isEqualTo(id);
        assertThat(enabled.getLoginUser(first).getId()).isEqualTo(id);
        assertThat(stored(id).getUserPassword()).isEqualTo(PasswordHashes.legacyHash(OLD_PASSWORD));
        assertThat(stored(id).getCredentialVersion()).isZero();
    }

    @Test
    void loginMigrationLosesToPasswordChangeAndRemainsRegisteredUntilFinished() throws Exception {
        String account = register(compatible);
        MockHttpServletRequest first = login(compatible, account, OLD_PASSWORD);
        long id = compatible.getLoginUser(first).getId();
        var reachedMigration = new CountDownLatch(1);
        var finishMigration = new CountDownLatch(1);
        UserMapper delayedMapper = mock(UserMapper.class, delegatesTo(mapper));
        doAnswer(call -> {
            reachedMigration.countDown();
            assertThat(finishMigration.await(10, TimeUnit.SECONDS)).isTrue();
            return mapper.replaceCredentials(id, call.getArgument(1), 0L, call.getArgument(3), 0L);
        }).when(delayedMapper).replaceCredentials(eq(id), anyString(), eq(0L), anyString(), eq(0L));
        MockHttpServletRequest staleLogin = new MockHttpServletRequest();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var login = workers.submit(() -> enabled(delayedMapper).userLogin(account, OLD_PASSWORD, staleLogin));
            try {
                assertThat(reachedMigration.await(10, TimeUnit.SECONDS)).isTrue();
                changePassword(userMvc(enabled(mapper)), first, OLD_PASSWORD, NEW_PASSWORD, NEW_PASSWORD)
                        .andExpect(jsonPath("$.code").value(0));
                String epoch = UUID.randomUUID().toString();
                assertThat(barrierCommand("pause", epoch)).isEqualTo(epoch);
                assertThat(barrierCommand("seal", epoch)).isEqualTo("busy");
                finishMigration.countDown();
                assertThatThrownBy(() -> login.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class);
                assertThat(staleLogin.getSession(false)).isNull();
                assertThat(barrierCommand("seal", epoch)).matches("[0-9]+\\.[0-9]+");
            } finally {
                finishMigration.countDown();
            }
        }
        assertThat(stored(id).getCredentialVersion()).isEqualTo(1L);
        assertThat(compatible.getLoginUser(login(compatible, account, NEW_PASSWORD)).getId()).isEqualTo(id);
    }

    @Test
    void passwordChangeRetriesWhenConcurrentLoginOnlyReplacesTheHash() throws Exception {
        String account = register(compatible);
        MockHttpServletRequest first = login(compatible, account, OLD_PASSWORD);
        long id = compatible.getLoginUser(first).getId();
        var reachedPasswordChange = new CountDownLatch(1);
        var finishPasswordChange = new CountDownLatch(1);
        UserMapper delayedMapper = mock(UserMapper.class, delegatesTo(mapper));
        doAnswer(call -> {
            reachedPasswordChange.countDown();
            assertThat(finishPasswordChange.await(10, TimeUnit.SECONDS)).isTrue();
            return mapper.replaceCredentials(id, call.getArgument(1), 0L, call.getArgument(3), 1L);
        }).when(delayedMapper).replaceCredentials(eq(id), eq(PasswordHashes.legacyHash(OLD_PASSWORD)), eq(0L),
                anyString(), eq(1L));
        UserService enabled = enabled(mapper);
        MockMvc mvc = userMvc(enabled(delayedMapper));
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var change = workers.submit(() -> changePassword(mvc, first, OLD_PASSWORD, NEW_PASSWORD, NEW_PASSWORD)
                    .andExpect(jsonPath("$.data").value(true)));
            try {
                assertThat(reachedPasswordChange.await(10, TimeUnit.SECONDS)).isTrue();
                MockHttpServletRequest second = login(enabled, account, OLD_PASSWORD);
                assertThat(stored(id).getUserPassword()).startsWith("$argon2id$");
                assertThat(stored(id).getCredentialVersion()).isZero();
                finishPasswordChange.countDown();
                change.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> enabled.getLoginUser(second)).isInstanceOf(BusinessException.class);
                assertThat(stored(id).getCredentialVersion()).isEqualTo(1L);
            } finally {
                finishPasswordChange.countDown();
            }
        }
    }

    private String register(UserService service) {
        String account = "credentials-fixture-" + UUID.randomUUID();
        fixtureIds.add(service.userRegister(account, OLD_PASSWORD, OLD_PASSWORD));
        return account;
    }

    private MockHttpServletRequest login(UserService users, String account, String rawPassword) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        users.userLogin(account, rawPassword, request);
        return request;
    }

    private User stored(long id) {
        return mapper.selectOneById(id);
    }

    private UserService enabled(UserMapper userMapper) {
        UserServiceImpl service = new UserServiceImpl(barrier, true);
        ReflectionTestUtils.setField(service, "mapper", userMapper);
        return service;
    }

    private String barrierCommand(String action, String epoch) {
        return redis.execute(BARRIER_SCRIPT, List.of(BARRIER_NAMESPACE + ":writes"), action, epoch);
    }

    private MockMvc userMvc(UserService users) {
        var controller = new AspectJProxyFactory(new UserController(users));
        controller.addAspect(new WriteAdmissionAspect(barrier));
        UserController proxied = controller.getProxy();
        return MockMvcBuilders.standaloneSetup(proxied)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private ResultActions changePassword(
            MockMvc mvc, MockHttpServletRequest session, String current, String replacement, String confirmation)
            throws Exception {
        return mvc.perform(post("/user/change-password").session((MockHttpSession) session.getSession())
                .contentType("application/json").content("""
                        {"currentPassword":"%s","newPassword":"%s","confirmPassword":"%s"}
                        """.formatted(current, replacement, confirmation)));
    }
}

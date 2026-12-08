package com.zdan.paimengaicodemother.mapper;

import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.spring.FlexTransactionManager;
import com.mybatisflex.spring.boot.MybatisFlexAutoConfiguration;
import com.zaxxer.hikari.HikariDataSource;
import com.zdan.paimengaicodemother.agent.PythonAgentClient;
import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.config.MyBatisFlexConfig;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.constant.AppConstant;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.model.dto.app.AppAddRequest;
import com.zdan.paimengaicodemother.model.dto.app.AppQueryRequest;
import com.zdan.paimengaicodemother.model.dto.chathistory.ChatHistoryQueryRequest;
import com.zdan.paimengaicodemother.model.dto.user.UserQueryRequest;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.ChatHistory;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.service.AppService;
import com.zdan.paimengaicodemother.service.ChatImageService;
import com.zdan.paimengaicodemother.service.ChatHistoryService;
import com.zdan.paimengaicodemother.service.ScreenshotService;
import com.zdan.paimengaicodemother.service.UserService;
import com.zdan.paimengaicodemother.service.impl.AppServiceImpl;
import com.zdan.paimengaicodemother.service.impl.ChatHistoryServiceImpl;
import com.zdan.paimengaicodemother.service.impl.PasswordHashes;
import com.zdan.paimengaicodemother.service.impl.UserServiceImpl;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringJUnitConfig(PostgresRepositoryTest.RepositoryConfiguration.class)
@ContextConfiguration(initializers = ConfigDataApplicationContextInitializer.class)
@ActiveProfiles("test")
@Transactional
@MockitoBean(types = {
        ScreenshotService.class, WorkspaceProperties.class, GenerationTaskCoordinator.class, GenerationTaskStore.class,
        WriteBarrier.class, com.zdan.paimengaicodemother.task.WorkspacePublicationService.class
})
class PostgresRepositoryTest {

    private static final long LEGACY_USER_ID = 191_000_000_000_000_001L;
    private static final long LEGACY_APP_ID = 191_000_000_000_000_002L;
    private static final LocalDateTime LEGACY_TIME = LocalDateTime.of(2023, 1, 2, 3, 4, 5);
    private static final String TEST_PASSWORD = "test-password";

    @Autowired
    private UserService userService;

    @Autowired
    private AppService appService;

    @Autowired
    private ChatHistoryService chatHistoryService;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private AppMapper appMapper;

    @Autowired
    private ChatHistoryMapper chatHistoryMapper;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private PythonAgentClient agent;

    @Test
    void registrationAndLoginUseTheUniqueAccountIndexRule() {
        String account = "PgO'Clock  ";
        long id = userService.userRegister(account, TEST_PASSWORD, TEST_PASSWORD);

        User user = userService.getById(id);
        assertThat(id).isPositive();
        assertThat(user.getUserAccount()).isEqualTo(account);
        assertThat(user.getCreateTime()).isNotNull();
        assertThat(user.getUpdateTime()).isNotNull();
        assertThat(user.getIsDelete()).isZero();

        MockHttpServletRequest request = new MockHttpServletRequest();
        assertThat(userService.userLogin("pGO'cLOCK", TEST_PASSWORD, request).getId()).isEqualTo(id);
        assertThat((User) request.getSession().getAttribute("user_login"))
                .extracting(User::getUserAccount, User::getUserPassword, User::getUserRole)
                .containsOnlyNulls();
        assertThat(userService.getLoginUser(request).getId()).isEqualTo(id);
        assertThatThrownBy(() -> userService.userLogin(account, "different-password", request))
                .isInstanceOf(BusinessException.class).hasMessage("用户不存在或密码错误");
        assertThatThrownBy(() -> userService.userRegister("pgo'clock ", TEST_PASSWORD, TEST_PASSWORD))
                .isInstanceOf(BusinessException.class).hasMessage("账号重复");

        UserQueryRequest query = new UserQueryRequest();
        query.setUserAccount("o'cLo");
        query.setSortField("createTime");
        assertThat(userService.list(userService.getQueryWrapper(query))).extracting(User::getId).containsExactly(id);

        User duplicate = User.builder().userAccount("PGO'CLOCK").userPassword("test-digest").build();
        assertThatThrownBy(() -> userMapper.insertSelective(duplicate)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void migratedIdsAndOwnershipArePreservedWhenEditing() {
        User owner = insertLegacyOwner();
        insertApp(LEGACY_APP_ID, "旧应用", owner.getId(), 0, LEGACY_TIME);

        MockHttpServletRequest request = new MockHttpServletRequest();
        assertThat(userService.userLogin("lEGACY oWNER  ", TEST_PASSWORD, request).getId()).isEqualTo(LEGACY_USER_ID);
        User updatedUser = User.builder().id(LEGACY_USER_ID).userName("Legacy O'Clock").build();
        assertThat(userService.updateById(updatedUser)).isTrue();
        assertThat(userService.getById(LEGACY_USER_ID).getUpdateTime()).isAfter(LEGACY_TIME);
        UserQueryRequest userQuery = new UserQueryRequest();
        userQuery.setUserName("o'cLo");
        assertThat(userService.list(userService.getQueryWrapper(userQuery))).extracting(User::getId)
                .containsExactly(LEGACY_USER_ID);

        App app = appService.getById(LEGACY_APP_ID);
        assertThat(app.getUserId()).isEqualTo(LEGACY_USER_ID);
        assertThat(app.getUpdateTime()).isEqualTo(LEGACY_TIME);
        App update = App.builder().id(LEGACY_APP_ID).appName("编辑后的旧应用").build();
        assertThat(appService.updateById(update)).isTrue();

        App edited = appService.getById(LEGACY_APP_ID);
        assertThat(edited.getAppName()).isEqualTo(update.getAppName());
        assertThat(edited.getUserId()).isEqualTo(owner.getId());
        assertThat(edited.getCreateTime()).isEqualTo(LEGACY_TIME);
        assertThat(edited.getUpdateTime()).isAfter(LEGACY_TIME);
    }

    @Test
    void createsAppAndPaginatesCaseInsensitiveSearchAndFeaturedApps() {
        User owner = insertLegacyOwner();
        when(agent.route(anyString())).thenReturn("html");

        AppAddRequest request = new AppAddRequest();
        request.setInitPrompt("O'Clock Demo");
        long newId = appService.createApp(request, owner);
        App created = appService.getById(newId);
        assertThat(newId).isPositive();
        assertThat(created.getAppName()).isEqualTo("O'Clock Demo");
        assertThat(created.getUserId()).isEqualTo(owner.getId());
        assertThat(created.getCodeGenType()).isEqualTo("html");
        assertThat(created.getCreateTime()).isAfter(LEGACY_TIME);
        assertThat(created.getPriority()).isZero();

        int featured = AppConstant.GOOD_APP_PRIORITY;
        insertApp(LEGACY_APP_ID, "o'CLOCK start", owner.getId(), featured, LEGACY_TIME);
        insertApp(LEGACY_APP_ID + 1, "O'Clock Next", owner.getId(), featured, LEGACY_TIME.plusDays(1));
        insertApp(LEGACY_APP_ID + 2, "Unrelated", owner.getId(), featured, LEGACY_TIME.plusDays(2));

        AppQueryRequest query = new AppQueryRequest();
        query.setAppName("o'cLoCk");
        query.setUserId(owner.getId());
        query.setSortField("createTime");
        Page<App> firstPage = appService.page(Page.of(1, 2), appService.getQueryWrapper(query));
        assertThat(firstPage.getTotalRow()).isEqualTo(3);
        assertThat(firstPage.getRecords()).extracting(App::getId).containsExactly(newId, LEGACY_APP_ID + 1);
        assertThat(appService.page(Page.of(2, 2), appService.getQueryWrapper(query)).getRecords())
                .extracting(App::getId).containsExactly(LEGACY_APP_ID);

        query.setPriority(featured);
        assertThat(appService.page(Page.of(1, 10), appService.getQueryWrapper(query)).getRecords())
                .extracting(App::getId).containsExactly(LEGACY_APP_ID + 1, LEGACY_APP_ID);
        query.setSortOrder("ascend");
        assertThat(appService.page(Page.of(1, 10), appService.getQueryWrapper(query)).getRecords())
                .extracting(App::getId).containsExactly(LEGACY_APP_ID, LEGACY_APP_ID + 1);
    }

    @Test
    void rejectedAppCreationDoesNotRouteOrWriteTheAppOrItsAttachments() {
        User owner = insertLegacyOwner();
        long image = LEGACY_APP_ID + 1;
        jdbc.update("""
                INSERT INTO user_image_attachment (id, user_id, object_key, mime_type, size_bytes, width, height)
                VALUES (?, ?, ?, 'image/png', 75, 2, 2)
                """, image, owner.getId(), "chat-attachments/" + UUID.randomUUID() + ".png");
        var request = new AppAddRequest();
        String prompt = "字".repeat(1001);
        request.setInitPrompt(prompt);
        request.setInitImageIds(List.of(image));
        doThrow(new BusinessException(ErrorCode.PARAMS_ERROR, "输入内容过长，不要超过 1000 字"))
                .when(agent).validateInput(prompt);

        assertThatThrownBy(() -> appService.createApp(request, owner))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
        verify(agent).validateInput(prompt);
        verify(agent, never()).route(anyString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app WHERE \"userId\" = ?", Integer.class, owner.getId()))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT app_id FROM user_image_attachment WHERE id = ?", Long.class, image))
                .isNull();
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void appCreationAtomicallyBindsOwnedImagesAndStoresStringIds() throws Exception {
        long ownerId = ThreadLocalRandom.current().nextLong(1_000_000, Long.MAX_VALUE - 10);
        long unbound = ownerId + 1;
        long shared = ownerId + 2;
        long missing = ownerId + 3;
        var owner = User.builder().id(ownerId).build();
        when(agent.route(anyString())).thenReturn("html");
        try {
            for (long id : List.of(unbound, shared)) {
                jdbc.update("""
                        INSERT INTO user_image_attachment (id, user_id, object_key, mime_type, size_bytes, width, height)
                        VALUES (?, ?, ?, 'image/png', 75, 2, 2)
                        """, id, ownerId, "chat-attachments/" + UUID.randomUUID() + ".png");
            }
            var rejected = new AppAddRequest();
            rejected.setInitImageIds(List.of(unbound, missing));
            assertThatThrownBy(() -> appService.createApp(rejected, owner)).isInstanceOf(BusinessException.class);
            assertThat(jdbc.queryForObject("SELECT app_id FROM user_image_attachment WHERE id = ?", Long.class, unbound))
                    .isNull();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM app WHERE \"userId\" = ?", Integer.class, ownerId))
                    .isZero();

            var request = new AppAddRequest();
            request.setInitImageIds(List.of(shared, unbound, shared));
            var ready = new CountDownLatch(2);
            var begin = new CountDownLatch(1);
            try (var calls = Executors.newVirtualThreadPerTaskExecutor()) {
                java.util.concurrent.Callable<Long> create = () -> {
                    ready.countDown();
                    if (!begin.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("并发建站未开始");
                    }
                    try {
                        return appService.createApp(request, owner);
                    } catch (BusinessException error) {
                        return 0L;
                    }
                };
                var first = calls.submit(create);
                var second = calls.submit(create);
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                begin.countDown();
                long firstId = first.get(10, TimeUnit.SECONDS);
                long secondId = second.get(10, TimeUnit.SECONDS);
                assertThat(List.of(firstId, secondId)).contains(0L);
                long appId = Math.max(firstId, secondId);
                assertThat(appId).isPositive();
                var app = appService.getById(appId);
                assertThat(app.getInitPrompt()).isEqualTo(ChatImageService.IMAGE_ONLY_PROMPT);
                verify(agent, atLeastOnce()).validateInput(ChatImageService.IMAGE_ONLY_PROMPT);
                assertThat(app.getInitImageIds()).containsExactly(shared, unbound);
                assertThat(jdbc.queryForObject("""
                        SELECT jsonb_typeof(init_image_ids -> 0) FROM app WHERE id = ?
                        """, String.class, appId)).isEqualTo("string");
                assertThat(jdbc.queryForList("""
                        SELECT app_id FROM user_image_attachment WHERE user_id = ?
                        """, Long.class, ownerId)).containsExactly(appId, appId);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM app WHERE \"userId\" = ?", Integer.class, ownerId))
                        .isEqualTo(1);
            }
        } finally {
            jdbc.update("DELETE FROM user_image_attachment WHERE user_id = ?", ownerId);
            jdbc.update("DELETE FROM app WHERE \"userId\" = ?", ownerId);
        }
    }

    @Test
    void deployKeyLookupMatchesUniqueIndexAndFiltersLogicallyDeletedApps() {
        User owner = insertLegacyOwner();
        insertApp(LEGACY_APP_ID, "旧部署", owner.getId(), 0, LEGACY_TIME);
        App update = App.builder().id(LEGACY_APP_ID).deployKey("PgO'Key  ").build();
        assertThat(appService.updateById(update)).isTrue();

        AppQueryRequest query = new AppQueryRequest();
        query.setDeployKey("pGO'kEY ");
        assertThat(appService.list(appService.getQueryWrapper(query))).extracting(App::getDeployKey)
                .containsExactly(update.getDeployKey());
        query.setDeployKey("pGO'kE");
        assertThat(appService.list(appService.getQueryWrapper(query))).isEmpty();

        assertThat(appMapper.deleteById(LEGACY_APP_ID)).isEqualTo(1);
        assertThat(appService.getById(LEGACY_APP_ID)).isNull();
        query.setDeployKey("pGO'kEY ");
        assertThat(appService.list(appService.getQueryWrapper(query))).isEmpty();
        assertThat(jdbc.queryForObject("SELECT \"isDelete\" FROM app WHERE id = ?", Integer.class, LEGACY_APP_ID))
                .isEqualTo(1);

        App duplicate = App.builder().userId(owner.getId()).deployKey("PGO'KEY").build();
        assertThatThrownBy(() -> appMapper.insertSelective(duplicate)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void oldAndNewChatMessagesRemainInPostgresWithStableOrdering() {
        User owner = insertLegacyOwner();
        insertApp(LEGACY_APP_ID, "旧对话应用", owner.getId(), 0, LEGACY_TIME);
        insertChatMessage(LEGACY_APP_ID + 10, "Legacy Question", "user");
        insertChatMessage(LEGACY_APP_ID + 11, "Legacy Answer", "ai");

        chatHistoryService.addChatMessage(LEGACY_APP_ID, "New Question", "user", owner);
        chatHistoryService.addChatMessage(LEGACY_APP_ID, "New Answer", "ai", owner);
        var pageQuery = new ChatHistoryQueryRequest();
        pageQuery.setAppId(LEGACY_APP_ID);
        Page<ChatHistory> history = chatHistoryService.page(Page.of(1, 10), chatHistoryService.getQueryWrapper(pageQuery));

        assertThat(history.getRecords()).extracting(ChatHistory::getMessage)
                .containsExactly("New Answer", "New Question", "Legacy Answer", "Legacy Question");
        assertThat(history.getRecords()).allSatisfy(message -> {
            assertThat(message.getAppId()).isEqualTo(LEGACY_APP_ID);
            assertThat(message.getUserId()).isEqualTo(LEGACY_USER_ID);
            assertThat(message.getIsDelete()).isZero();
        });
        ChatHistory newAnswer = history.getRecords().getFirst();
        assertThat(newAnswer.getId()).isPositive();
        assertThat(newAnswer.getCreateTime()).isAfter(LEGACY_TIME);
        assertThat(newAnswer.getUpdateTime()).isNotNull();
        assertThat(history.getRecords().getLast().getId()).isEqualTo(LEGACY_APP_ID + 10);
        pageQuery.setLastCreateTime(LEGACY_TIME.plusDays(1));
        assertThat(chatHistoryService.list(chatHistoryService.getQueryWrapper(pageQuery))).extracting(ChatHistory::getId).containsExactly(LEGACY_APP_ID + 11, LEGACY_APP_ID + 10);

        ChatHistoryQueryRequest query = new ChatHistoryQueryRequest();
        query.setAppId(LEGACY_APP_ID);
        query.setMessage("lEGACY aNSWER");
        assertThat(chatHistoryService.list(chatHistoryService.getQueryWrapper(query))).extracting(ChatHistory::getId)
                .containsExactly(LEGACY_APP_ID + 11);

        pageQuery.setLastCreateTime(null);
        assertThat(chatHistoryMapper.deleteByQuery(chatHistoryService.getQueryWrapper(pageQuery))).isEqualTo(4);
        assertThat(chatHistoryService.list(chatHistoryService.getQueryWrapper(pageQuery))).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM chat_history WHERE "appId" = ? AND "isDelete" = 1
                """, Integer.class, LEGACY_APP_ID)).isEqualTo(4);
        assertThat(jdbc.queryForObject("""
                SELECT "updateTime" FROM chat_history WHERE id = ?
                """, LocalDateTime.class, LEGACY_APP_ID + 10)).isAfter(LEGACY_TIME);
    }

    @Test
    void rejectsSortFieldsOutsideTheWhitelist() {
        AppQueryRequest appQuery = new AppQueryRequest();
        appQuery.setSortField("unknownColumn");
        assertThatThrownBy(() -> appService.getQueryWrapper(appQuery))
                .isInstanceOf(BusinessException.class).hasMessage("应用排序字段非法");
        UserQueryRequest userQuery = new UserQueryRequest();
        userQuery.setSortField("userPassword");
        assertThatThrownBy(() -> userService.getQueryWrapper(userQuery))
                .isInstanceOf(BusinessException.class).hasMessage("用户排序字段非法");
        ChatHistoryQueryRequest historyQuery = new ChatHistoryQueryRequest();
        historyQuery.setSortField("unknownColumn");
        assertThatThrownBy(() -> chatHistoryService.getQueryWrapper(historyQuery))
                .isInstanceOf(BusinessException.class).hasMessage("历史排序字段非法");
    }

    private User insertLegacyOwner() {
        User owner = User.builder()
                .id(LEGACY_USER_ID)
                .userAccount("Legacy Owner")
                .userPassword(PasswordHashes.legacyHash(TEST_PASSWORD))
                .createTime(LEGACY_TIME)
                .updateTime(LEGACY_TIME)
                .build();
        assertThat(userMapper.insertSelective(owner)).isEqualTo(1);
        return owner;
    }

    private void insertApp(long id, String name, long ownerId, int priority, LocalDateTime time) {
        App app = App.builder()
                .id(id)
                .appName(name)
                .userId(ownerId)
                .priority(priority)
                .createTime(time)
                .updateTime(time)
                .build();
        assertThat(appMapper.insertSelective(app)).isEqualTo(1);
    }

    private void insertChatMessage(long id, String message, String type) {
        ChatHistory history = ChatHistory.builder()
                .id(id)
                .appId(LEGACY_APP_ID)
                .userId(LEGACY_USER_ID)
                .message(message)
                .messageType(type)
                .createTime(LEGACY_TIME)
                .updateTime(LEGACY_TIME)
                .build();
        assertThat(chatHistoryMapper.insertSelective(history)).isEqualTo(1);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @MapperScan(basePackageClasses = UserMapper.class)
    @Import({MyBatisFlexConfig.class, DeployProperties.class, UserServiceImpl.class, AppServiceImpl.class,
            ChatHistoryServiceImpl.class})
    @ImportAutoConfiguration(MybatisFlexAutoConfiguration.class)
    static class RepositoryConfiguration {

        @Bean
        HikariDataSource dataSource(@Value("${paimeng.test.postgres.url}") String url,
                                    @Value("${paimeng.test.postgres.username}") String username,
                                    @Value("${paimeng.test.postgres.password}") String password,
                                    @Value("${spring.datasource.driver-class-name}") String driver) {
            HikariDataSource dataSource = new HikariDataSource();
            dataSource.setDriverClassName(driver);
            dataSource.setJdbcUrl(url);
            dataSource.setUsername(username);
            dataSource.setPassword(password);
            return dataSource;
        }

        @Bean
        PlatformTransactionManager transactionManager() {
            return new FlexTransactionManager();
        }

        @Bean
        JdbcTemplate jdbcTemplate(SqlSessionFactory sqlSessionFactory) {
            // 通过同一个 Flex 数据源读取，核对 MyBatis 当前事务中的原始行。
            return new JdbcTemplate(sqlSessionFactory.getConfiguration().getEnvironment().getDataSource());
        }
    }
}

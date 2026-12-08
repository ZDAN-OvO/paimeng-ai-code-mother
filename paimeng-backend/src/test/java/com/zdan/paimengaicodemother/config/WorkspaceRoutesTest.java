package com.zdan.paimengaicodemother.config;

import com.zdan.paimengaicodemother.controller.AppController;
import com.zdan.paimengaicodemother.controller.StaticResourceController;
import com.zdan.paimengaicodemother.exception.GlobalExceptionHandler;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.service.AppService;
import com.zdan.paimengaicodemother.service.UserService;
import com.zdan.paimengaicodemother.service.impl.ProjectDownloadServiceImpl;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import com.zdan.paimengaicodemother.task.TaskEventSubscriptions;
import com.zdan.paimengaicodemother.task.WorkspaceDeliveryInProgressException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.zip.ZipInputStream;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WorkspaceRoutesTest {

    @TempDir
    Path repo;

    @Test
    void previewBridgeLoadsFromNestedHtmlAndKeepsAssetsUntouched() throws Exception {
        Path dist = Files.createDirectories(repo.resolve("tmp/code_output/vue_project_42/dist"));
        String index = "<!DOCTYPE html><html lang=\"zh-CN\"><head><base href=\"./assets/\">"
                + "<link rel=\"stylesheet\" href=\"app.css\"></head><body><div id=\"app\"></div></body></html>";
        Files.writeString(dist.resolve("index.html"), index);
        Files.writeString(dist.resolve("app.css"), "body { color: red; }");
        WorkspaceProperties workspace = new WorkspaceProperties(
                repo, repo.resolve("tmp").toString(), "code_output", "code_staging", "code_deploy", "screenshots");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new StaticResourceController(workspace, unlockedStore())).build();

        mvc.perform(get("/api/static/vue_project_42/dist/index.html").contextPath("/api"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<!DOCTYPE html><html lang=\"zh-CN\"><head>"
                        + "<script defer src=\"../../_visual-editor.js\"></script><base href=\"./assets/\">")))
                .andExpect(content().string(containsString("href=\"app.css\"")));
        mvc.perform(get("/api/static/_visual-editor.js").contextPath("/api"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("paimeng-visual-editor")));
        mvc.perform(get("/api/static/vue_project_42/dist/app.css").contextPath("/api"))
                .andExpect(status().isOk())
                .andExpect(content().string("body { color: red; }"));
        assertEquals(index, Files.readString(dist.resolve("index.html")));
    }

    @Test
    void previewAndDownloadReadTheSameExistingProjectFromBothWorkingDirectories() throws Exception {
        Path backend = Files.createDirectory(repo.resolve("paimeng-backend"));
        Path project = Files.createDirectories(repo.resolve("tmp/code_output/html_42"));
        byte[] index = "<!doctype html><p>Existing project</p>".getBytes(StandardCharsets.UTF_8);
        Files.write(project.resolve("index.html"), index);

        App app = new App();
        app.setCodeGenType("html");
        app.setUserId(7L);
        User owner = new User();
        owner.setId(7L);

        AppService appService = mock(AppService.class);
        when(appService.getById(42L)).thenReturn(app);
        UserService userService = mock(UserService.class);
        when(userService.getLoginUser(any(HttpServletRequest.class))).thenReturn(owner);

        for (Path workingDirectory : List.of(repo, backend)) {
            WorkspaceProperties workspace = new WorkspaceProperties(
                    workingDirectory, null, "code_output", "code_staging", "code_deploy", "screenshots");
            var store = unlockedStore();
            MockMvc mvc = MockMvcBuilders.standaloneSetup(
                    new StaticResourceController(workspace, store),
                    new AppController(appService, userService, new ProjectDownloadServiceImpl(store), workspace,
                            mock(GenerationTaskCoordinator.class), mock(TaskEventSubscriptions.class))).build();

            mvc.perform(get("/static/html_42/"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("<script defer src=\"../_visual-editor.js\"></script>")))
                    .andExpect(content().string(containsString("<p>Existing project</p>")));
            byte[] download = mvc.perform(get("/app/download/42"))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType("application/zip"))
                    .andReturn().getResponse().getContentAsByteArray();
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(download))) {
                assertEquals("index.html", zip.getNextEntry().getName());
                assertArrayEquals(index, zip.readAllBytes());
            }
        }
    }

    @Test
    void previewAndDownloadNeverServePrivateWorkspaceFiles() throws Exception {
        var workspace = new WorkspaceProperties(repo, repo.toString(), "code_output", "code_staging",
                "code_deploy", "screenshots");
        var project = Files.createDirectories(workspace.getCodeOutputRootDir().resolve("html_42"));
        Files.writeString(project.resolve("index.html"), "<p>公开预览</p>");
        Files.writeString(project.resolve(".env.local"), "fixture-secret");
        Files.writeString(Files.createDirectory(project.resolve(".git")).resolve("config"), "fixture-git");
        Files.createLink(project.resolve("linked.html"), project.resolve(".env.local"));
        var store = unlockedStore();
        var appService = mock(AppService.class);
        when(appService.getById(42L)).thenReturn(App.builder().codeGenType("html").userId(7L).build());
        var users = mock(UserService.class);
        when(users.getLoginUser(any(HttpServletRequest.class))).thenReturn(User.builder().id(7L).build());
        var mvc = MockMvcBuilders.standaloneSetup(new StaticResourceController(workspace, store),
                new AppController(appService, users, new ProjectDownloadServiceImpl(store), workspace, null, null))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(get("/static/html_42/.git/config")).andExpect(status().isNotFound());
        mvc.perform(get("/static/html_42/.env.local")).andExpect(status().isNotFound());
        mvc.perform(get("/static/html_42/linked.html")).andExpect(status().isNotFound());
        byte[] archive = mvc.perform(get("/app/download/42")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            assertEquals("index.html", zip.getNextEntry().getName());
            org.junit.jupiter.api.Assertions.assertNull(zip.getNextEntry());
        }
        Files.writeString(project.resolve("index.html"), "<img src='/api/app/chat/images/1/content'>");
        mvc.perform(get("/static/html_42/index.html")).andExpect(status().isNotFound());
        mvc.perform(get("/app/download/42")).andExpect(content().contentType("application/json"));
    }

    @Test
    void previewHostServesOnlyStaticRoutesAndIgnoresForwardedHost() throws Exception {
        var workspace = new WorkspaceProperties(repo, repo.toString(), "code_output", "code_staging", "code_deploy", "screenshots");
        var interceptor = new PreviewHostInterceptor("127.0.0.1:8123");
        var store = unlockedStore();
        var mvc = MockMvcBuilders.standaloneSetup(new StaticResourceController(workspace, store),
                new BusinessRoutes()).addInterceptors(interceptor).build();

        mvc.perform(get("/api/static/_visual-editor.js").contextPath("/api").header("Host", "127.0.0.1:8123"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/static/_visual-editor.js").contextPath("/api").header("Host", "localhost:8123")
                        .header("X-Forwarded-Host", "127.0.0.1:8123"))
                .andExpect(status().isNotFound());
        for (String route : BusinessRoutes.ROUTES) {
            var session = new org.springframework.mock.web.MockHttpSession();
            session.setAttribute("userLoginState", new User());
            mvc.perform(get("/api" + route).contextPath("/api").session(session)
                            .header("Host", "127.0.0.1:8123").header("X-Forwarded-Host", "localhost:8123"))
                    .andExpect(status().isNotFound());
            mvc.perform(get("/api" + route).contextPath("/api").session(session)
                            .header("Host", "localhost:8123"))
                    .andExpect(status().isOk());
        }
    }

    @org.springframework.web.bind.annotation.RestController
    static class BusinessRoutes {
        static final List<String> ROUTES = List.of("/user/get/login", "/chatHistory/app/42",
                "/app/chat/images/upload", "/app/chat/images/7/content", "/internal/v1/apps/42");

        @org.springframework.web.bind.annotation.GetMapping({"/user/get/login", "/chatHistory/app/42",
                "/app/chat/images/upload", "/app/chat/images/7/content", "/internal/v1/apps/42"})
        String get() {
            return "authorized response";
        }
    }

    @Test
    void reportsHttp409BeforeBuildingAStaticResponse() throws Exception {
        var workspace = new WorkspaceProperties(repo, repo.toString(), "code_output", "code_staging", "code_deploy", "screenshots");
        var store = mock(GenerationTaskStore.class);
        when(store.snapshotDeliveredWorkspace(anyLong(), any())).thenThrow(new WorkspaceDeliveryInProgressException());
        var mvc = MockMvcBuilders.standaloneSetup(new StaticResourceController(workspace, store))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/static/html_42/index.html"))
                .andExpect(status().isConflict())
                .andExpect(content().string(containsString("稍后重试")));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "PG_TEST_JDBC_URL", matches = "jdbc:postgresql:.+")
    void previewAndDownloadReturnConflictWhileDeliveryHoldsThePostgresLock() throws Exception {
        var dataSource = new DriverManagerDataSource(System.getenv("PG_TEST_JDBC_URL"),
                System.getenv("PG_TEST_USERNAME"), System.getenv("PG_TEST_PASSWORD"));
        long appId = ThreadLocalRandom.current().nextLong(1_000_000, Long.MAX_VALUE);
        var workspace = new WorkspaceProperties(repo, repo.toString(), "code_output", "code_staging",
                "code_deploy", "screenshots");
        Path project = Files.createDirectories(workspace.getCodeOutputRootDir().resolve("html_" + appId));
        Files.writeString(project.resolve("index.html"), "<p>已交付版本</p>");

        var app = new App();
        app.setCodeGenType("html");
        app.setUserId(7L);
        var owner = new User();
        owner.setId(7L);
        var apps = mock(AppService.class);
        when(apps.getById(appId)).thenReturn(app);
        var users = mock(UserService.class);
        when(users.getLoginUser(any(HttpServletRequest.class))).thenReturn(owner);
        var store = new GenerationTaskStore(dataSource);
        var mvc = MockMvcBuilders.standaloneSetup(new StaticResourceController(workspace, store),
                        new AppController(apps, users, new ProjectDownloadServiceImpl(store), workspace,
                                mock(GenerationTaskCoordinator.class), mock(TaskEventSubscriptions.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        var preview = "/static/html_" + appId + "/index.html";
        var download = "/app/download/" + appId;

        try (var writer = dataSource.getConnection()) {
            var lock = new JdbcTemplate(new SingleConnectionDataSource(writer, true));
            lock.query("SELECT pg_advisory_lock(hashtextextended(?, 0))", row -> { }, "delivery:" + appId);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                mvc.perform(get(preview)).andExpect(status().isConflict());
                mvc.perform(get(download)).andExpect(status().isConflict());
            });
        }

        mvc.perform(get(preview)).andExpect(status().isOk());
        mvc.perform(get(download)).andExpect(status().isOk()).andExpect(content().contentType("application/zip"));
    }

    private static GenerationTaskStore unlockedStore() {
        var store = mock(GenerationTaskStore.class);
        when(store.snapshotDeliveredWorkspace(anyLong(), any())).thenAnswer(
                invocation -> invocation.<Supplier<?>>getArgument(1).get());
        return store;
    }
}

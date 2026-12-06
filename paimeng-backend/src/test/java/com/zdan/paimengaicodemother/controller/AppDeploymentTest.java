package com.zdan.paimengaicodemother.controller;

import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.GlobalExceptionHandler;
import com.zdan.paimengaicodemother.model.dto.app.AppQueryRequest;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.model.vo.AppVO;
import com.zdan.paimengaicodemother.service.AppService;
import com.zdan.paimengaicodemother.service.ScreenshotService;
import com.zdan.paimengaicodemother.service.UserService;
import com.zdan.paimengaicodemother.service.impl.AppServiceImpl;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class AppDeploymentTest {

    @TempDir
    Path root;

    @Test
    @Timeout(15)
    void redeploysAnExistingKeyAndOnlyReplacesTheCoverAfterAnUploadSucceeds() throws Exception {
        String deployKey = "legacy";
        String base = "https://sites.example.test:8443";
        String deployUrl = base + "/" + deployKey + "/";
        String screenshotUrl = "http://host.docker.internal/" + deployKey + "/";
        String oldCover = "https://cover.example.test/original.jpg";
        String nextCover = "https://cover.example.test/new.jpg";
        var workspace = workspace();
        Path output = Files.createDirectories(workspace.getCodeOutputRootDir().resolve("html_42"));
        Files.writeString(output.resolve("index.html"), "<h1>已发布</h1>");
        var delivered = mock(GenerationTaskStore.class);
        when(delivered.readDeliveredWorkspace(eq(42L), any())).thenAnswer(
                call -> call.<Supplier<?>>getArgument(1).get());

        var failedCover = new CompletableFuture<String>();
        var successfulCover = new CompletableFuture<String>();
        var screenshots = mock(ScreenshotService.class);
        when(screenshots.generateAndUploadScreenshot(screenshotUrl)).thenAnswer(call -> failedCover.join())
                .thenAnswer(call -> successfulCover.join());
        var barrier = mock(WriteBarrier.class);
        var publication = mock(WriteBarrier.Ticket.class);
        var failed = mock(WriteBarrier.Ticket.class);
        var successful = mock(WriteBarrier.Ticket.class);
        var failedClosed = new CountDownLatch(1);
        var successfulClosed = new CountDownLatch(1);
        doAnswer(call -> {
            failedClosed.countDown();
            return null;
        }).when(failed).close();
        doAnswer(call -> {
            successfulClosed.countDown();
            return null;
        }).when(successful).close();
        when(barrier.begin("app.publish:42")).thenReturn(publication);
        when(publication.child("app.screenshot:42")).thenReturn(failed, successful);

        var owner = new User();
        owner.setId(7L);
        var users = mock(UserService.class);
        when(users.getLoginUser(any())).thenReturn(owner);
        var app = App.builder().id(42L).userId(7L).deployKey(deployKey).codeGenType("html").cover(oldCover).build();
        var apps = spy(new AppServiceImpl(users, screenshots, null, null, delivered, workspace,
                new DeployProperties(base, "https://studio.example.test", "http://host.docker.internal"),
                barrier, mock(PlatformTransactionManager.class)));
        doReturn(app).when(apps).getById(42L);
        doAnswer(call -> {
            App update = call.getArgument(0);
            if (update.getCover() != null) {
                app.setCover(update.getCover());
            } else {
                app.setDeployKey(update.getDeployKey());
                app.setDeployedTime(update.getDeployedTime());
            }
            return true;
        }).when(apps).updateById(any(App.class));

        var mvc = MockMvcBuilders.standaloneSetup(new AppController(apps, users, null, workspace, null, null))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String body = """
                {"appId":42}
                """;
        mvc.perform(post("/app/deploy").contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("Host", "sites.example.test:8123"))
                .andExpect(jsonPath("$.message").value("发布站点必须与平台 API 使用不同主机"));
        verifyNoInteractions(delivered, screenshots, barrier);

        try {
            mvc.perform(post("/app/deploy").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(jsonPath("$.data").value(deployUrl));
            assertThat(app.getDeployedTime()).isNotNull();
            assertThat(app.getCover()).isEqualTo(oldCover);
            assertThat(Files.readString(workspace.getCodeDeployRootDir().resolve(deployKey).resolve("index.html")))
                    .isEqualTo("<h1>已发布</h1>");

            failedCover.completeExceptionally(new IllegalStateException("模拟截图失败"));
            assertThat(failedClosed.await(5, TimeUnit.SECONDS)).isTrue();
            verify(failed).fail(any());
            assertThat(app.getCover()).isEqualTo(oldCover);

            mvc.perform(post("/app/deploy").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(jsonPath("$.data").value(deployUrl));
            successfulCover.complete(nextCover);
            assertThat(successfulClosed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(app.getCover()).isEqualTo(nextCover);
        } finally {
            failedCover.cancel(false);
            successfulCover.cancel(false);
        }
    }

    @Test
    void returnsFeaturedDeploymentKeysAndCoversWithoutALogin() throws Exception {
        var app = App.builder().id(42L).deployKey("legacy").cover("https://cover.example.test/app.jpg").build();
        var view = new AppVO();
        view.setId(app.getId());
        view.setDeployKey(app.getDeployKey());
        view.setCover(app.getCover());
        var page = Page.<App>of(1, 10);
        page.setRecords(List.of(app));
        var apps = mock(AppService.class);
        var users = mock(UserService.class);
        var query = new QueryWrapper();
        when(apps.getQueryWrapper(any(AppQueryRequest.class))).thenReturn(query);
        when(apps.page(ArgumentMatchers.<Page<App>>any(), eq(query))).thenReturn(page);
        when(apps.getAppVOList(List.of(app))).thenReturn(List.of(view));
        var mvc = MockMvcBuilders.standaloneSetup(new AppController(apps, users, null, workspace(), null, null)).build();

        mvc.perform(post("/app/good/list/page/vo").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"pageNum":1,"pageSize":10}
                                """))
                .andExpect(jsonPath("$.data.records[0].deployKey").value(app.getDeployKey()))
                .andExpect(jsonPath("$.data.records[0].cover").value(app.getCover()));
        verifyNoInteractions(users);
    }

    private WorkspaceProperties workspace() {
        return new WorkspaceProperties(root.toString(), "code_output", "code_staging", "code_deploy", "screenshots");
    }
}

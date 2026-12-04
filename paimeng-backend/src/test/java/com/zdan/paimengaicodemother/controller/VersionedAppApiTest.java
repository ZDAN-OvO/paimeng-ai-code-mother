package com.zdan.paimengaicodemother.controller;

import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.GlobalExceptionHandler;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.service.ProjectDownloadService;
import com.zdan.paimengaicodemother.service.UserService;
import com.zdan.paimengaicodemother.service.impl.AppServiceImpl;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.*;
import com.zdan.paimengaicodemother.source.state.VersionedAppOperations;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class VersionedAppApiTest {

    private static final long APP_ID = 42L;
    private static final long OWNER = 7L;
    private static final long STRANGER = 8L;
    private static final UUID ARTIFACT = UUID.fromString("8cc6ca01-1c2f-485c-86eb-8d1ab367f662");
    private static final String COMMIT = "a".repeat(40);
    private static final String CONFIRMATION_BODY = """
            {"appId":"42","artifactId":"8cc6ca01-1c2f-485c-86eb-8d1ab367f662"}
            """;
    private static final String PUBLISH_BODY = """
            {"appId":"42","confirmationToken":"fixture-confirmation"}
            """;

    @TempDir
    Path root;

    private final SourceWorkspaceState state = new SourceWorkspaceState(
            APP_ID, OWNER, UUID.randomUUID(), 2, Status.ACTIVE, null);
    private final SourceWorkspaceStore states = mock(SourceWorkspaceStore.class);
    private final GenerationTaskCoordinator tasks = mock(GenerationTaskCoordinator.class);
    private final GenerationTaskStore delivered = mock(GenerationTaskStore.class);
    private final ProjectDownloadService downloads = mock(ProjectDownloadService.class);
    private final UserService users = mock(UserService.class);
    private final WriteBarrier barrier = mock(WriteBarrier.class);
    private final DefaultListableBeanFactory handlers = new DefaultListableBeanFactory();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var workspace = new WorkspaceProperties(root.toString(), "code_output", "code_staging",
                "code_deploy", "screenshots");
        var deployment = new DeployProperties("https://sites.example.test", "https://studio.example.test");
        var operations = new VersionedAppOperations(states, deployment, barrier,
                handlers.getBeanProvider(Generation.class), handlers.getBeanProvider(Restore.class),
                handlers.getBeanProvider(Deletion.class), handlers.getBeanProvider(Delivery.class),
                mock(com.zdan.paimengaicodemother.source.guard.SourceContentGuard.class));
        var apps = spy(new AppServiceImpl(users, null, null, tasks, delivered, workspace, deployment, barrier,
                mock(PlatformTransactionManager.class)));
        ReflectionTestUtils.setField(apps, "versionedApps", operations);
        doReturn(App.builder().id(APP_ID).userId(OWNER).sourceVersioned(true).build()).when(apps).getById(APP_ID);
        var controller = new AppController(apps, users, downloads, workspace, tasks, null);
        ReflectionTestUtils.setField(controller, "versionedApps", operations);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(OWNER).build());
        when(states.findVersioned(APP_ID)).thenReturn(Optional.of(state));
        when(states.isVersioned(APP_ID)).thenReturn(true);
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void oldDeploymentRequiresConfirmationBeforeItTouchesTheLegacyDirectory() throws Exception {
        mvc.perform(post("/app/deploy").contentType(MediaType.APPLICATION_JSON).content("{\"appId\":42}"))
                .andExpect(jsonPath("$.code").value(40901))
                .andExpect(jsonPath("$.data.status").value("CONFIRMATION_REQUIRED"));
        when(users.getLoginUser(any())).thenReturn(User.builder().id(STRANGER).build());
        mvc.perform(post("/app/deploy").contentType(MediaType.APPLICATION_JSON).content("{\"appId\":42}"))
                .andExpect(jsonPath("$.code").value(40000));
        verifyNoInteractions(delivered, barrier);
    }

    @Test
    void missingGenerationDeliveryAndRestoreHandlersFailWithoutUsingLegacyPaths() throws Exception {
        mvc.perform(post("/app/chat/tasks").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appId\":42,\"message\":\"fixture\",\"clientRequestId\":\"one\"}"))
                .andExpect(jsonPath("$.message").value("版本化源码生成处理器未配置"));
        mvc.perform(post("/app/deploy/confirm").contentType(MediaType.APPLICATION_JSON).content(CONFIRMATION_BODY))
                .andExpect(jsonPath("$.message").value("版本化产物处理器未配置"));
        mvc.perform(post("/app/deploy/publish").contentType(MediaType.APPLICATION_JSON).content(PUBLISH_BODY))
                .andExpect(jsonPath("$.message").value("版本化产物处理器未配置"));
        var reclaimed = new SourceWorkspaceState(APP_ID, OWNER, state.repositoryId(), 3, Status.RECLAIMED, null);
        when(states.findVersioned(APP_ID)).thenReturn(Optional.of(reclaimed));
        mvc.perform(get("/app/download/{appId}", APP_ID))
                .andExpect(jsonPath("$.message").value("版本化源码恢复处理器未配置"));
        verifyNoInteractions(tasks, delivered, downloads, barrier);
    }

    @Test
    void legacyAppCannotSubmitThroughEitherPublicGenerationRoute() throws Exception {
        when(states.findVersioned(APP_ID)).thenReturn(Optional.empty());
        when(states.isVersioned(APP_ID)).thenReturn(false);
        mvc.perform(post("/app/chat/tasks").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appId\":42,\"message\":\"fixture\",\"clientRequestId\":\"one\"}"))
                .andExpect(jsonPath("$.code").value(40400))
                .andExpect(jsonPath("$.message").value("应用不存在或尚未完成源码迁移"));
        var stream = mvc.perform(get("/app/chat/gen/code").param("appId", "42").param("message", "fixture"))
                .andReturn().getResponse();
        assertThat(stream.getContentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
        assertThat(stream.getContentAsString()).contains("event: business-error", "\"code\":40400",
                "应用不存在或尚未完成源码迁移");
        verifyNoInteractions(tasks, delivered, barrier);
    }

    @Test
    void confirmationAndPublicationPassTheAuthorizedTargetAndWriteTickets() throws Exception {
        var delivery = mock(Delivery.class);
        handlers.registerSingleton("delivery", delivery);
        var confirmTicket = mock(WriteBarrier.Ticket.class);
        var publishTicket = mock(WriteBarrier.Ticket.class);
        when(barrier.begin("app.source-confirm:42")).thenReturn(confirmTicket);
        when(barrier.begin("app.source-publish:42")).thenReturn(publishTicket);
        when(delivery.confirm(state, ARTIFACT, confirmTicket)).thenReturn(
                new Confirmation(ARTIFACT, COMMIT, "fixture-confirmation", null));
        when(delivery.publish(state, "fixture-confirmation", publishTicket)).thenReturn(
                new Publication(PublicationStatus.BACKUP_PENDING, ARTIFACT, COMMIT, null));

        mvc.perform(post("/app/deploy/confirm").contentType(MediaType.APPLICATION_JSON).content(CONFIRMATION_BODY))
                .andExpect(jsonPath("$.data.artifactId").value(ARTIFACT.toString()))
                .andExpect(jsonPath("$.data.token").value("fixture-confirmation"));
        mvc.perform(post("/app/deploy/publish").contentType(MediaType.APPLICATION_JSON).content(PUBLISH_BODY))
                .andExpect(jsonPath("$.data.status").value("BACKUP_PENDING"))
                .andExpect(jsonPath("$.data.commitId").value(COMMIT));
        verify(confirmTicket).close();
        verify(publishTicket).close();
        verifyNoInteractions(delivered);
    }

    @Test
    void versionedDownloadStreamsTheDraftSnapshotThroughTheApplicationRoute() throws Exception {
        var locked = mock(SourceWorkspace.LockedWorkspace.class);
        when(states.withActiveWorkspace(eq(state), any())).thenAnswer(call ->
                call.<SourceWorkspace.LockedOperation<Object>>getArgument(1).run(locked));
        doAnswer(call -> {
            Path destination = call.getArgument(0);
            Files.writeString(destination.resolve("package-lock.json"), "{}");
            Files.createDirectory(destination.resolve("docs"));
            Files.writeString(destination.resolve("docs/readme.md"), "合成说明");
            return null;
        }).when(locked).copyDraft(any());

        var response = mvc.perform(get("/app/download/{appId}", APP_ID)).andReturn().getResponse();
        assertThat(response.getContentType()).isEqualTo("application/zip");
        assertThat(response.getHeader("Content-Disposition")).isEqualTo("attachment; filename=\"42.zip\"");
        var entries = new HashMap<String, String>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                entries.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(entries).containsOnlyKeys("package-lock.json", "docs/readme.md")
                .containsEntry("docs/readme.md", "合成说明");
        verify(states).withActiveWorkspace(eq(state), any());
        verifyNoInteractions(downloads);
    }

    @Test
    void deletionRejectsNonOwnersAndKeepsAnUnsettledTombstonePending() throws Exception {
        var ticket = mock(WriteBarrier.Ticket.class);
        var tombstone = new SourceWorkspaceState(APP_ID, OWNER, state.repositoryId(), 3, Status.DELETING, Instant.now());
        when(barrier.begin("app.source-delete:42")).thenReturn(ticket);
        when(states.registerDeletion(APP_ID, ticket)).thenReturn(tombstone);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(STRANGER).build());
        var deletionRequest = post("/app/delete").contentType(MediaType.APPLICATION_JSON).content("{\"id\":42}");
        mvc.perform(deletionRequest).andExpect(jsonPath("$.code").value(40101));
        verifyNoInteractions(states, barrier);

        when(users.getLoginUser(any())).thenReturn(User.builder().id(OWNER).build());
        mvc.perform(deletionRequest).andExpect(jsonPath("$.code").value(40902))
                .andExpect(jsonPath("$.message").value("应用删除已登记，版本化源码删除处理器未配置"));
        var deletion = mock(Deletion.class);
        handlers.registerSingleton("deletion", deletion);
        mvc.perform(deletionRequest).andExpect(jsonPath("$.code").value(40902));
        when(states.deletionCompleted(tombstone)).thenReturn(false, true);
        mvc.perform(deletionRequest).andExpect(jsonPath("$.data").value(true));
        verify(deletion, times(2)).continueDeletion(tombstone, ticket);
        verifyNoInteractions(tasks);
    }
}

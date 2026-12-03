package com.zdan.paimengaicodemother.mapper;

import com.zdan.paimengaicodemother.agent.PythonAgentClient;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteAdmissionAspect;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.model.dto.app.AppAddRequest;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.service.AppService;
import com.zdan.paimengaicodemother.service.ScreenshotService;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringJUnitConfig
@ContextConfiguration(classes = PostgresRepositoryTest.RepositoryConfiguration.class,
        initializers = ConfigDataApplicationContextInitializer.class)
@ActiveProfiles("test")
@Transactional
@MockitoBean(types = {ScreenshotService.class, WorkspaceProperties.class, GenerationTaskCoordinator.class,
        GenerationTaskStore.class, WriteBarrier.class})
class SourceWorkspacePersistenceTest {

    private static final long OWNER_ID = 490_001L;
    private static final long LEGACY_APP_ID = 490_002L;

    @Autowired
    private AppService apps;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private WorkspaceProperties properties;
    @MockitoBean
    private PythonAgentClient agent;

    @Test
    void createsIndependentRepositoryIdentitiesAndKeepsThemAfterDisablingNewApps() {
        jdbc.update("INSERT INTO app(id, \"userId\") VALUES (?, ?)", LEGACY_APP_ID, OWNER_ID);
        var states = new SourceWorkspaceStore(jdbc.getDataSource(), properties);
        assertThat(apps.getById(LEGACY_APP_ID).getSourceVersioned()).isFalse();
        assertThat(states.findVersioned(LEGACY_APP_ID)).isEmpty();
        assertThat(apps.getById(createApp()).getSourceVersioned()).isFalse();

        setCreationFlag(true);
        long first;
        long second;
        try {
            first = createApp();
            second = createApp();
        } finally {
            setCreationFlag(false);
        }
        SourceWorkspaceState state = states.requireLive(first);
        assertThat(state.appId()).isEqualTo(first);
        assertThat(state.ownerId()).isEqualTo(OWNER_ID);
        assertThat(state.generation()).isEqualTo(1);
        assertThat(state.status()).isEqualTo(Status.NEW);
        assertThat(state.repositoryId()).isNotEqualTo(states.requireLive(second).repositoryId());
        assertThat(apps.getById(first).getSourceVersioned()).isTrue();
        assertThat(states.findVersioned(createApp())).isEmpty();
    }

    @Test
    void rejectsStaleGenerationsAndPreservesIdentityThroughoutReclaimRestore() {
        setCreationFlag(true);
        long id;
        try {
            id = createApp();
        } finally {
            setCreationFlag(false);
        }
        var states = new SourceWorkspaceStore(jdbc.getDataSource(), properties);
        var ticket = mock(WriteBarrier.Ticket.class);
        var newState = states.requireLive(id);
        assertThatThrownBy(() -> states.requireActive(newState)).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE app_source_workspace SET workspace_status = 'ACTIVE' WHERE app_id = ?", id);
        var active = states.requireActive(states.requireLive(id));
        var reclaimed = states.markReclaimed(active, ticket);
        assertThat(reclaimed.generation()).isEqualTo(active.generation() + 1);
        assertThatThrownBy(() -> states.advanceGeneration(active, ticket)).isInstanceOf(BusinessException.class);

        var restored = states.markRestored(reclaimed, ticket);
        assertThat(restored.repositoryId()).isEqualTo(active.repositoryId());
        assertThat(restored.generation()).isEqualTo(reclaimed.generation() + 1);
        assertThat(states.requireActive(restored)).isEqualTo(restored);
        assertThatThrownBy(() -> states.requireActive(active)).isInstanceOf(BusinessException.class);

        jdbc.update("""
                UPDATE app_source_workspace SET workspace_status = 'DELETING', deletion_requested_at = now()
                WHERE app_id = ?
                """, id);
        var tombstone = states.findDeletion(id).orElseThrow();
        assertThat(tombstone.deletionRequestedAt()).isNotNull();
        assertThat(states.deletionCompleted(tombstone)).isFalse();
        assertThat(states.pendingDeletions(100)).contains(tombstone);
        assertThatThrownBy(() -> states.requireLive(id)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> states.markReclaimed(restored, ticket)).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE app SET \"isDelete\" = 1 WHERE id = ?", id);
        assertThat(states.isVersioned(id)).isTrue();
        assertThat(states.findVersioned(id)).isEmpty();
        assertThat(states.deletionCompleted(tombstone)).isTrue();
        assertThat(states.pendingDeletions(100)).doesNotContain(tombstone);
    }

    @Test
    void creationStopsBeforeRoutingOrPersistingWhenWritesArePaused() {
        var barrier = mock(WriteBarrier.class);
        when(barrier.begin(endsWith(".createApp")))
                .thenThrow(new BusinessException(ErrorCode.OPERATION_ERROR, "正在停写维护，请稍后重试"));
        AppService target = AopTestUtils.getUltimateTargetObject(apps);
        var aspectProxy = new AspectJProxyFactory(target);
        aspectProxy.addAspect(new WriteAdmissionAspect(barrier));
        AppService guardedApps = aspectProxy.getProxy();
        var request = new AppAddRequest();
        request.setInitPrompt("暂停期间的合成应用");
        assertThatThrownBy(() -> guardedApps.createApp(request, User.builder().id(OWNER_ID).build()))
                .isInstanceOf(BusinessException.class).hasMessage("正在停写维护，请稍后重试");
        verify(barrier).begin(endsWith(".createApp"));
        verifyNoInteractions(agent);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void deletionRegistersOneDurableIntentUnderTheSharedAdmissionLock() {
        setCreationFlag(true);
        long id;
        try {
            id = createApp();
        } finally {
            setCreationFlag(false);
        }
        var states = new SourceWorkspaceStore(dataSource, properties);
        var ticket = mock(WriteBarrier.Ticket.class);
        var taskId = UUID.randomUUID();
        var before = states.requireLive(id);
        try (var workspace = mockConstruction(SourceWorkspace.class, (instance, context) ->
                when(instance.withLock(eq(Long.toString(id)), any())).thenAnswer(invocation -> {
                    assertThat(jdbc.queryForObject(
                            "SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))",
                            Boolean.class, "admission:" + id)).isFalse();
                    return invocation.<SourceWorkspace.LockedOperation<Object>>getArgument(1).run(null);
                }))) {
            jdbc.update("""
                    INSERT INTO generation_task(task_id, app_id, user_id, client_request_id, code_gen_type, message,
                        status, staging_path, current_path, backup_path)
                    VALUES (?, ?, ?, 'fixture', 'html', 'fixture', 'RUNNING', 'stage', 'draft', 'backup')
                    """, taskId, id, OWNER_ID);
            assertThatThrownBy(() -> states.registerDeletion(id, ticket))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("应用正在生成");
            assertThat(states.findDeletion(id)).isEmpty();

            jdbc.update("UPDATE generation_task SET status = 'FAILED' WHERE task_id = ?", taskId);
            var tombstone = states.registerDeletion(id, ticket);
            assertThat(tombstone.generation()).isEqualTo(before.generation() + 1);
            assertThat(tombstone.repositoryId()).isEqualTo(before.repositoryId());
            assertThat(states.registerDeletion(id, ticket)).isEqualTo(tombstone);
            assertThat(states.pendingDeletions(100)).contains(tombstone);
            assertThat(states.deletionCompleted(tombstone)).isFalse();
        } finally {
            jdbc.update("DELETE FROM generation_task WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM app_source_workspace WHERE app_id = ?", id);
            jdbc.update("DELETE FROM app WHERE id = ?", id);
        }
    }

    private long createApp() {
        when(agent.route(anyString())).thenReturn("html");
        var request = new AppAddRequest();
        request.setInitPrompt("合成源码应用");
        return apps.createApp(request, User.builder().id(OWNER_ID).build());
    }

    private void setCreationFlag(boolean enabled) {
        AppService target = AopTestUtils.getUltimateTargetObject(apps);
        ReflectionTestUtils.setField(target, "sourceHistoryEnabled", enabled);
    }
}

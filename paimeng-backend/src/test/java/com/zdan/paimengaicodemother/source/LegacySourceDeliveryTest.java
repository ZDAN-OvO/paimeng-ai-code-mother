package com.zdan.paimengaicodemother.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.config.PreviewHostInterceptor;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.controller.AppController;
import com.zdan.paimengaicodemother.controller.StaticResourceController;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.GlobalExceptionHandler;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.service.AppService;
import com.zdan.paimengaicodemother.service.ProjectDownloadService;
import com.zdan.paimengaicodemother.service.UserService;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Deletion;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Delivery;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.DeliveryState;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Generation;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Preview;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Publication;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.PublicationStatus;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Restore;
import com.zdan.paimengaicodemother.source.state.VersionedAppOperations;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class LegacySourceDeliveryTest {
    private static final long APP = 1900000000000000059L;
    private static final long OWNER = 7L;
    private static final long STRANGER = 8L;
    private static final String PROJECT = "vue_project_" + APP;
    private static final String PREVIEW_HOST = "preview.example.test";
    private static final String API_HOST = "studio.example.test";
    private static final String PUBLIC_URL = "https://sites.example.test/oldKey/";

    @TempDir
    Path fixture;

    private final ObjectMapper json = new ObjectMapper();
    private final SourceWorkspaceState live = new SourceWorkspaceState(
            APP, OWNER, UUID.randomUUID(), 1, SourceWorkspaceState.Status.ACTIVE, null);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final SourceWorkspaceStore states = mock(SourceWorkspaceStore.class);
    private final UserService users = mock(UserService.class);
    private final Delivery fixed = mock(Delivery.class);
    private final WriteBarrier barrier = mock(WriteBarrier.class);
    private final WriteBarrier.Ticket ticket = mock(WriteBarrier.Ticket.class);
    private final ProjectDownloadService oldDownload = mock(ProjectDownloadService.class);
    private MockMvc mvc;
    private LegacySourceDelivery compatibility;
    private UUID secret = UUID.randomUUID();
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");
    private boolean fixedDelivered;
    private boolean mappingHidden;
    private String previewRelative = PROJECT + "/dist";
    private String downloadRelative = PROJECT;

    @BeforeEach
    void setUp() throws Exception {
        var paths = new WorkspaceProperties(fixture.toString(), "output", "stage", "deploy", "shots");
        var deploy = new DeployProperties("https://sites.example.test", "https://studio.example.test");
        var volume = mock(SourceWorkspace.class);
        when(volume.withLock(eq(Long.toString(APP)), any())).thenAnswer(call ->
                call.<SourceWorkspace.LockedOperation<?>>getArgument(1).run(null));
        compatibility = new LegacySourceDelivery(db, paths.getCodeOutputRootDir(), volume, deploy);
        when(db.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<?>>any(), eq(APP)))
                .thenAnswer(call -> mappingHidden ? List.of() : List.of(call.<RowMapper<?>>getArgument(1).mapRow(row(), 0)));
        when(db.update(contains("SET preview_secret"), eq(APP), any(UUID.class))).thenAnswer(call -> {
            assertThat(call.<UUID>getArgument(2)).isEqualTo(secret);
            secret = UUID.randomUUID();
            return 1;
        });
        when(barrier.begin(anyString())).thenReturn(ticket);
        when(states.findVersioned(APP)).thenReturn(Optional.of(live));
        when(states.isVersioned(APP)).thenReturn(true);
        when(fixed.status(live)).thenReturn(new DeliveryState(null, null));
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("delivery", fixed);
        var operations = new VersionedAppOperations(states, deploy, barrier, beans.getBeanProvider(Generation.class),
                beans.getBeanProvider(Restore.class), beans.getBeanProvider(Deletion.class),
                beans.getBeanProvider(Delivery.class), mock(SourceContentGuard.class), compatibility);
        var apps = mock(AppService.class);
        when(apps.getById(APP)).thenReturn(App.builder().id(APP).userId(OWNER).sourceVersioned(true).build());
        when(users.getLoginUser(any())).thenReturn(User.builder().id(OWNER).build());
        var appController = new AppController(apps, users, oldDownload, paths, null, null);
        ReflectionTestUtils.setField(appController, "versionedApps", operations);
        var staticController = new StaticResourceController(paths, mock(GenerationTaskStore.class), states,
                null, compatibility);
        mvc = MockMvcBuilders.standaloneSetup(appController, staticController)
                .addInterceptors(new PreviewHostInterceptor(PREVIEW_HOST))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        Path project = paths.getCodeOutputRootDir().resolve(PROJECT);
        Files.createDirectories(project.resolve("dist/assets"));
        Files.writeString(project.resolve("dist/index.html"), "<script src=\"assets/site.js\"></script>");
        Files.writeString(project.resolve("dist/assets/site.js"), "const prior = true");
        Files.writeString(project.resolve("package.json"), "{\"name\":\"old-app\"}");
        Files.writeString(project.resolve("diagnostics.tmp"), "合成忽略文件");
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("src/App.vue"), "<template>旧源码</template>");
        Files.createDirectories(project.resolve("coverage"));
        Files.writeString(project.resolve("coverage/summary.txt"), "合成历史下载内容");
        Files.createDirectories(project.resolve("node_modules/dependency"));
        Files.writeString(project.resolve("node_modules/dependency/index.js"), "合成依赖");
    }

    @Test
    void ownerCapabilityRequiresPreviewHostAndAuthorizesEachResource() throws Exception {
        String url = ownerUrl();
        mvc.perform(get(url).contextPath("/api").header(HttpHeaders.HOST, PREVIEW_HOST))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(content().string("<script src=\"assets/site.js\"></script>"));
        mvc.perform(get(url + "assets/site.js").contextPath("/api").header(HttpHeaders.HOST, PREVIEW_HOST))
                .andExpect(status().isOk()).andExpect(content().string("const prior = true"));
        assertMissing(url, API_HOST);
        assertMissing(url + "assets/site.js", API_HOST);
        assertMissing(url.replace("/" + APP + "/", "/1/"), PREVIEW_HOST);
        assertMissing(url + "package.json", PREVIEW_HOST);
        assertMissing("/api/static/" + PROJECT + "/dist/index.html", PREVIEW_HOST);
        assertMissing("/api/static/" + PROJECT + "/dist/assets/site.js", PREVIEW_HOST);
        assertThat(compatibility.preview(APP, token(url), "../package.json")).isNull();

        when(users.getLoginUser(any())).thenReturn(User.builder().id(STRANGER).build());
        mvc.perform(get("/app/source/status").param("appId", Long.toString(APP)))
                .andExpect(jsonPath("$.code").value(40101)).andExpect(jsonPath("$.data.delivery").doesNotExist());
        mvc.perform(post("/app/source/legacy-preview/revoke").contentType(MediaType.APPLICATION_JSON)
                        .content(appBody()))
                .andExpect(jsonPath("$.code").value(40101));
        verifyNoInteractions(barrier);
    }

    @Test
    void capabilitiesExpireRotateAndNeverReviveAfterAReadyFixedBuildOrTombstone() throws Exception {
        String issued = ownerUrl();
        String signed = token(issued);
        int signature = issued.indexOf(signed) + signed.indexOf('.') + 1;
        char different = issued.charAt(signature) == 'A' ? 'B' : 'A';
        for (String suffix : List.of("", "assets/site.js")) {
            assertMissing(issued.substring(0, signature) + different + issued.substring(signature + 1) + suffix,
                    PREVIEW_HOST);
        }
        now = Instant.ofEpochSecond(Long.parseLong(signed.substring(0, signed.indexOf('.'))));
        assertMissing(issued, PREVIEW_HOST);
        assertMissing(issued + "assets/site.js", PREVIEW_HOST);
        String beforeRevocation = ownerUrl();
        mvc.perform(post("/app/source/legacy-preview/revoke").contentType(MediaType.APPLICATION_JSON)
                        .content(appBody()))
                .andExpect(jsonPath("$.data").value(true));
        verify(barrier).begin("app.source-revoke-legacy-preview:" + APP);
        assertMissing(beforeRevocation, PREVIEW_HOST);
        assertMissing(beforeRevocation + "assets/site.js", PREVIEW_HOST);
        String renewed = ownerUrl();
        assertThat(renewed).isNotEqualTo(beforeRevocation);
        mvc.perform(get(renewed).contextPath("/api").header(HttpHeaders.HOST, PREVIEW_HOST)).andExpect(status().isOk());
        mappingHidden = true;
        assertMissing(renewed, PREVIEW_HOST);
        assertMissing(renewed + "assets/site.js", PREVIEW_HOST);
        mappingHidden = false;
        fixedDelivered = true;
        assertMissing(renewed, PREVIEW_HOST);
        assertMissing(renewed + "assets/site.js", PREVIEW_HOST);
        mvc.perform(get("/app/source/status").param("appId", Long.toString(APP)))
                .andExpect(jsonPath("$.data.delivery.legacyPreview").doesNotExist())
                .andExpect(jsonPath("$.data.delivery.legacyPublicationUrl").value(PUBLIC_URL));
    }

    @Test
    void downloadKeepsTheLegacySourceRangeUntilAReadyFixedBuildAndDoesNotFallBackForBadMappings() throws Exception {
        var response = mvc.perform(get("/app/download/{appId}", APP))
                .andExpect(content().contentType("application/zip"))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + APP + ".zip\""))
                .andReturn().getResponse();
        assertThat(zipFiles(response.getContentAsByteArray()))
                .containsOnlyKeys("src/App.vue", "package.json", "coverage/summary.txt")
                .containsEntry("src/App.vue", "<template>旧源码</template>")
                .containsEntry("coverage/summary.txt", "合成历史下载内容");
        verify(states, never()).withActiveWorkspace(any(), any());
        for (String wrong : new String[]{null, "../" + PROJECT, PROJECT + "/dist", "vue_project_1",
                fixture.resolve(PROJECT).toString()}) {
            downloadRelative = wrong;
            mvc.perform(get("/app/download/{appId}", APP)).andExpect(jsonPath("$.code").value(40400));
        }
        verify(states, never()).withActiveWorkspace(any(), any());
        when(users.getLoginUser(any())).thenReturn(User.builder().id(STRANGER).build());
        mvc.perform(get("/app/download/{appId}", APP)).andExpect(jsonPath("$.code").value(40101));
        when(users.getLoginUser(any())).thenReturn(User.builder().id(OWNER).build());
        fixedDelivered = true;
        var locked = mock(SourceWorkspace.LockedWorkspace.class);
        when(states.withActiveWorkspace(eq(live), any())).thenAnswer(call ->
                call.<SourceWorkspace.LockedOperation<?>>getArgument(1).run(locked));
        when(barrier.begin("app.source-access:" + APP)).thenReturn(null);
        doAnswer(call -> Files.writeString(call.<Path>getArgument(0).resolve("fixed-source.txt"), "新版源码"))
                .when(locked).copyDraft(any());
        var newResponse = mvc.perform(get("/app/download/{appId}", APP))
                .andExpect(content().contentType("application/zip")).andReturn().getResponse();
        assertThat(zipFiles(newResponse.getContentAsByteArray())).containsExactlyEntriesOf(Map.of("fixed-source.txt", "新版源码"));
        verifyNoInteractions(oldDownload);
    }

    @Test
    void rejectsInvalidPreviewMappingsAndKeepsThePublicAddressAfterVersionedPublication() throws Exception {
        for (String wrong : new String[]{null, "../" + PROJECT + "/dist", PROJECT, "vue_project_1/dist",
                fixture.resolve(PROJECT).toString()}) {
            previewRelative = wrong;
            mvc.perform(get("/app/source/status").param("appId", Long.toString(APP)))
                    .andExpect(jsonPath("$.data.delivery.legacyPreview").doesNotExist())
                    .andExpect(jsonPath("$.data.delivery.legacyPublicationUrl").value(PUBLIC_URL));
        }
        previewRelative = PROJECT + "/dist";
        String legacyUrl = ownerUrl();
        mvc.perform(post("/app/deploy/confirm").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appId\":\"" + APP + "\",\"artifactId\":\"" + token(legacyUrl) + "\"}"))
                .andExpect(jsonPath("$.code").value(50000)).andExpect(jsonPath("$.data.token").doesNotExist());
        verify(fixed, never()).confirm(any(), any(), any());

        fixedDelivered = true;
        UUID artifact = UUID.randomUUID();
        String commit = "a".repeat(40);
        var preview = new Preview(artifact, commit, "/api/static/v/" + UUID.randomUUID() + "/", null, false);
        when(fixed.status(live)).thenReturn(new DeliveryState(preview,
                new Publication(PublicationStatus.PUBLISHED, artifact, commit, PUBLIC_URL)));
        mvc.perform(get("/app/source/status").param("appId", Long.toString(APP)))
                .andExpect(jsonPath("$.data.delivery.legacyPreview").doesNotExist())
                .andExpect(jsonPath("$.data.delivery.legacyPublicationUrl").doesNotExist())
                .andExpect(jsonPath("$.data.delivery.preview.artifactId").value(artifact.toString()))
                .andExpect(jsonPath("$.data.delivery.publication.url").value(PUBLIC_URL));
    }

    private ResultSet row() throws java.sql.SQLException {
        var row = mock(ResultSet.class);
        when(row.getLong("id")).thenReturn(APP);
        when(row.getLong("owner_id")).thenReturn(OWNER);
        when(row.getObject("repository_id", UUID.class)).thenReturn(live.repositoryId());
        when(row.getObject("preview_secret", UUID.class)).thenReturn(secret);
        when(row.getObject(eq("db_time"), eq(java.time.OffsetDateTime.class))).thenReturn(now.atOffset(ZoneOffset.UTC));
        when(row.getString("codeGenType")).thenReturn("vue_project");
        when(row.getString("deploy_key")).thenReturn("oldKey");
        when(row.getString("preview_relative")).thenReturn(previewRelative);
        when(row.getString("download_relative")).thenReturn(downloadRelative);
        when(row.getBoolean("fixed_delivered")).thenReturn(fixedDelivered);
        return row;
    }

    private String ownerUrl() throws Exception {
        String content = mvc.perform(get("/app/source/status").param("appId", Long.toString(APP)))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(jsonPath("$.data.appId").value(Long.toString(APP)))
                .andExpect(jsonPath("$.data.delivery.legacyPreview.artifactId").doesNotExist())
                .andExpect(jsonPath("$.data.delivery.legacyPreview.expiresAt").exists())
                .andExpect(jsonPath("$.data.delivery.legacyPublicationUrl").value(PUBLIC_URL))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(content).at("/data/delivery/legacyPreview/url").textValue();
    }

    private void assertMissing(String url, String host) throws Exception {
        mvc.perform(get(url).contextPath("/api").header(HttpHeaders.HOST, host)).andExpect(status().isNotFound());
    }

    private static String token(String url) {
        return url.split("/")[5];
    }

    private static String appBody() {
        return "{\"appId\":\"" + APP + "\"}";
    }

    private static Map<String, String> zipFiles(byte[] bytes) throws IOException {
        var entries = new HashMap<String, String>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (!entry.isDirectory()) {
                    entries.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        return entries;
    }
}

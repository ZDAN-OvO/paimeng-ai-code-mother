package com.zdan.paimengaicodemother.service;

import com.zdan.paimengaicodemother.manager.CosManager;
import com.zdan.paimengaicodemother.manager.ScreenshotManager;
import com.zdan.paimengaicodemother.service.impl.ScreenshotServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ScreenshotServiceTest {

    private static final String URL = "http://127.0.0.1/sample/";

    private final CosManager cos = mock(CosManager.class);
    private final ScreenshotManager screenshots = mock(ScreenshotManager.class);
    private final ScreenshotService service = new ScreenshotServiceImpl(cos, screenshots);

    @Test
    void preservesTheBrowserFailureAndSkipsUploadWhenNoScreenshotExists() {
        var reason = new IllegalStateException("截图页面返回 HTTP 404");
        when(screenshots.takeScreenshot(URL)).thenReturn(CompletableFuture.failedFuture(reason));

        assertThatThrownBy(() -> service.generateAndUploadScreenshot(URL)).hasRootCause(reason);
        verifyNoInteractions(cos);
    }

    @Test
    void removesTheLocalImageAfterUploadFailure(@TempDir Path directory) throws Exception {
        Path file = Files.createFile(directory.resolve("screenshot.jpg"));
        var reason = new IllegalStateException("COS 不可用");
        when(screenshots.takeScreenshot(URL)).thenReturn(CompletableFuture.completedFuture(file.toString()));
        when(cos.uploadFile(anyString(), eq(file.toFile()))).thenThrow(reason);

        assertThatThrownBy(() -> service.generateAndUploadScreenshot(URL)).isSameAs(reason);
        assertThat(file).doesNotExist();
    }
}

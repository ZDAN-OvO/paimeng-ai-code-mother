package com.zdan.paimengaicodemother.manager;

import com.sun.net.httpserver.HttpServer;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScreenshotManagerTest {

    @Test
    void reusesTheDriverAcrossValidAndFailedPagesAndReleasesItWhenSpringCloses(@TempDir Path root)
            throws Exception {
        var workspace = new WorkspaceProperties(root.toString(), "code_output", "code_staging",
                "code_deploy", "screenshots");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            int status = "/missing/".equals(path) ? 404 : 200;
            String contentType = "/text/".equals(path) ? "text/plain" : "text/html";
            byte[] body = "<!doctype html><h1>Paimeng</h1>".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, body.length);
            try (var response = exchange.getResponseBody()) {
                response.write(body);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            List<ProcessHandle> before = drivers();
            ProcessHandle driver;
            try (var context = new AnnotationConfigApplicationContext()) {
                context.registerBean(WorkspaceProperties.class, () -> workspace);
                context.register(ScreenshotManager.class);
                context.refresh();
                var screenshots = context.getBean(ScreenshotManager.class);
                assertThat(drivers()).containsExactlyElementsOf(before);

                assertThat(capture(screenshots, url + "/published/")).isRegularFile();
                List<ProcessHandle> running = drivers().stream().filter(process -> !before.contains(process)).toList();
                assertThat(running).hasSize(1);
                driver = running.getFirst();
                assertThatThrownBy(() -> capture(screenshots, url + "/missing/"))
                        .rootCause().hasMessageContaining("404");
                assertThatThrownBy(() -> capture(screenshots, url + "/text/"))
                        .rootCause().hasMessageContaining("text/plain");
                assertThat(capture(screenshots, url + "/published/")).isRegularFile();
                assertThat(drivers().stream().filter(process -> !before.contains(process)).toList())
                        .containsExactly(driver);
            }
            assertThat(driver.isAlive()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    private static Path capture(ScreenshotManager screenshots, String url) throws Exception {
        return Path.of(screenshots.takeScreenshot(url).get(40, TimeUnit.SECONDS));
    }

    private static List<ProcessHandle> drivers() {
        return ProcessHandle.current().descendants()
                .filter(process -> process.info().command().map(Path::of).map(Path::getFileName)
                        .map(Path::toString).filter(name -> name.matches("chromedriver(?:\\.exe)?")).isPresent())
                .toList();
    }
}

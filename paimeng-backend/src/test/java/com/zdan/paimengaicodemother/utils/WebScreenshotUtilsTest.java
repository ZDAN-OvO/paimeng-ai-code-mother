package com.zdan.paimengaicodemother.utils;

import com.sun.net.httpserver.HttpServer;
import io.github.bonigarcia.wdm.WebDriverManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openqa.selenium.chrome.ChromeDriver;

import javax.imageio.ImageIO;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebScreenshotUtilsTest {

    private static final String HTML = """
            <!doctype html><title>截图测试</title>
            <body style="background:#2255aa"><h1>Paimeng</h1></body>
            """;

    @Test
    void savesAReadableScreenshotOfTheLocalPage(@TempDir Path screenshotRootDir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] html = HTML.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, html.length);
            try (var body = exchange.getResponseBody()) {
                body.write(html);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            WebDriverManager.chromedriver().setup();
            var driver = new ChromeDriver(WebScreenshotUtils.chromeOptions());
            try {
                driver.get(url);
                assertEquals("截图测试", driver.getTitle());
                Path screenshot = Path.of(WebScreenshotUtils.doScreenshot(driver, screenshotRootDir));
                assertTrue(screenshot.startsWith(screenshotRootDir));
                var image = ImageIO.read(screenshot.toFile());
                assertNotNull(image);
                int center = image.getRGB(image.getWidth() / 2, image.getHeight() / 2);
                assertTrue((center & 0xff) > 140 && (center >> 16 & 0xff) < 70);
            } finally {
                driver.quit();
            }
        } finally {
            server.stop(0);
        }
    }
}

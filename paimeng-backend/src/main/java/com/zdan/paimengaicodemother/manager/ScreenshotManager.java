package com.zdan.paimengaicodemother.manager;

import cn.hutool.core.util.StrUtil;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.utils.WebScreenshotUtils;
import io.github.bonigarcia.wdm.WebDriverManager;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.NoSuchSessionException;
import org.openqa.selenium.NoSuchWindowException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.remote.UnreachableBrowserException;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 串行截图任务共用一个浏览器会话。
 */
@Component
@Slf4j
public class ScreenshotManager implements AutoCloseable {

    private final ExecutorService executor = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("app-screenshot").factory());
    private final WorkspaceProperties workspaceProperties;
    private WebDriver driver;

    public ScreenshotManager(WorkspaceProperties workspaceProperties) {
        this.workspaceProperties = workspaceProperties;
    }

    public CompletableFuture<String> takeScreenshot(String url) {
        return CompletableFuture.supplyAsync(() -> {
            if (driver == null) {
                String driverPath = System.getenv("CHROME_DRIVER_PATH");
                if (StrUtil.isNotBlank(driverPath)) {
                    System.setProperty("webdriver.chrome.driver", driverPath);
                } else {
                    WebDriverManager.chromedriver().setup();
                }
                ChromeOptions options = WebScreenshotUtils.chromeOptions();
                String browserPath = System.getenv("CHROME_BINARY");
                if (StrUtil.isNotBlank(browserPath)) {
                    options.setBinary(browserPath);
                }
                driver = new ChromeDriver(options);
            }
            try {
                driver.get(url);
                validatePage((JavascriptExecutor) driver);
                return WebScreenshotUtils.doScreenshot(driver, workspaceProperties.getScreenshotRootDir());
            } catch (NoSuchSessionException | NoSuchWindowException | UnreachableBrowserException error) {
                closeDriver();
                throw error;
            }
        }, executor);
    }

    private static void validatePage(JavascriptExecutor browser) {
        Object status = browser.executeScript("return performance.getEntriesByType('navigation')[0]?.responseStatus");
        if (!(status instanceof Number code) || code.intValue() < 200 || code.intValue() >= 300) {
            throw new IllegalStateException("截图页面未返回成功响应，HTTP 状态：" + status);
        }
        Object type = browser.executeScript("return document.contentType");
        if (!"text/html".equals(type) && !"application/xhtml+xml".equals(type)) {
            throw new IllegalStateException("截图页面未返回 HTML，内容类型：" + type);
        }
    }

    @PreDestroy
    @Override
    public void close() {
        // 先停止接收任务并等待已受理的任务结束，再退出浏览器。
        executor.close();
        closeDriver();
    }

    private void closeDriver() {
        if (driver == null) {
            return;
        }
        try {
            driver.quit();
        } catch (RuntimeException error) {
            log.warn("关闭截图浏览器失败", error);
        } finally {
            driver = null;
        }
    }
}

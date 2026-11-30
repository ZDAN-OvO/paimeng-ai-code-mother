package com.zdan.paimengaicodemother.utils;

import cn.hutool.core.img.ImgUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.RandomUtil;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.TakesScreenshot;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.openqa.selenium.support.ui.WebDriverWait;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

/**
 * 截图工具类
 *
 * @author LXH
 */
@Slf4j
public class WebScreenshotUtils {

    /**
     * 清理临时文件
     */
    public static void cleanupTempFiles(Path screenshotRootDir) {
        // 最多重试 3 次
        final int MAX_LOOP = 4;
        boolean deleted = false;
        for (int i = 0; i < MAX_LOOP && !deleted; i++) {
            try {
                deleted = FileUtil.clean(screenshotRootDir.toFile());
            } catch (Exception e) {
                log.error("删除临时文件失败, 重试次数：{}", i, e);
            }
        }
        if (!deleted && screenshotRootDir.toFile().exists()) {
            throw new IllegalStateException("无法清理临时截图文件");
        }
    }

    public static String doScreenshot(WebDriver webDriver, Path screenshotRootDir) {
        WebDriverWait wait = new WebDriverWait(webDriver, Duration.ofSeconds(10));
        wait.until(driver -> "complete".equals(((JavascriptExecutor) driver)
                .executeScript("return document.readyState")));
        byte[] screenshotBytes = ((TakesScreenshot) webDriver).getScreenshotAs(OutputType.BYTES);

        String rootPath = screenshotRootDir.resolve(UUID.randomUUID().toString().substring(0, 8)).toString();
        FileUtil.mkdir(rootPath);
        String imageSavePath = rootPath + File.separator + RandomUtil.randomNumbers(5) + ".png";
        String compressedImagePath = rootPath + File.separator + RandomUtil.randomNumbers(5) + "_compressed.jpg";
        try {
            saveImage(screenshotBytes, imageSavePath);
            compressImage(imageSavePath, compressedImagePath);
            return compressedImagePath;
        } catch (RuntimeException error) {
            deleteTemporaryFile(compressedImagePath);
            throw error;
        } finally {
            deleteTemporaryFile(imageSavePath);
        }
    }

    private static void deleteTemporaryFile(String path) {
        try {
            FileUtil.del(path);
        } catch (RuntimeException error) {
            log.warn("清理临时截图失败，路径：{}", path, error);
        }
    }

    public static ChromeOptions chromeOptions() {
        ChromeOptions options = new ChromeOptions();
        options.addArguments("--headless", "--disable-gpu", "--no-sandbox",
                "--disable-dev-shm-usage", "--window-size=1600,900", "--disable-extensions");
        options.setPageLoadTimeout(Duration.ofSeconds(30));
        return options;
    }

    /**
     * 保存图片到文件
     *
     * @param imageBytes 图片字节数组
     * @param imagePath  图片保存路径
     */
    private static void saveImage(byte[] imageBytes, String imagePath) {
        try {
            FileUtil.writeBytes(imageBytes, imagePath);
        } catch (Exception e) {
            log.error("保存图片失败：{}", imagePath, e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "保存图片失败");
        }
    }

    /**
     * 压缩图片
     *
     * @param originImagePath 原始图片路径
     * @param compressedImagePath 压缩后的图片保存路径
     */
    private static void compressImage(String originImagePath, String compressedImagePath) {
        // 压缩图片质量（0.1 = 10% 质量）
        final float COMPRESSION_QUALITY = 0.3f;
        try {
            ImgUtil.compress(
                    FileUtil.file(originImagePath),
                    FileUtil.file(compressedImagePath),
                    COMPRESSION_QUALITY
            );
        } catch (Exception e) {
            log.error("压缩图片失败：{} -> {}", originImagePath, compressedImagePath, e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "压缩图片失败");
        }
    }
}

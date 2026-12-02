package com.zdan.paimengaicodemother.manager;

import com.qcloud.cos.COSClient;
import com.qcloud.cos.exception.CosClientException;
import com.qcloud.cos.http.HttpMethodName;
import com.qcloud.cos.model.CopyObjectRequest;
import com.qcloud.cos.model.ObjectMetadata;
import com.qcloud.cos.model.PutObjectRequest;
import com.qcloud.cos.model.PutObjectResult;
import com.zdan.paimengaicodemother.config.CosClientConfig;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.time.Instant;
import java.util.Date;

/**
 * COS 对象存储管理器
 *
 * @author LXH
 */
@Component
@EnableConfigurationProperties(ChatImageProperties.class)
@Slf4j
public class CosManager {

    @Resource
    private CosClientConfig cosClientConfig;

    @Resource
    private COSClient cosClient;

    @Resource
    private ChatImageProperties chatImages;

    public void uploadPrivate(String key, File file, String mimeType) {
        var metadata = new ObjectMetadata();
        metadata.setContentType(mimeType);
        metadata.setContentLength(file.length());
        var request = new PutObjectRequest(privateBucket(), key, file);
        request.setMetadata(metadata);
        try {
            if (cosClient.putObject(request) == null) {
                throw imageStorageError();
            }
        } catch (CosClientException error) {
            throw imageStorageError();
        }
    }

    public InputStream openPrivate(String key) {
        try {
            return cosClient.getObject(privateBucket(), key).getObjectContent();
        } catch (CosClientException error) {
            throw imageStorageError();
        }
    }

    public String signPrivate(String key) {
        try {
            var expiry = Date.from(Instant.now().plusSeconds(chatImages.signExpireSeconds()));
            return cosClient.generatePresignedUrl(privateBucket(), key, expiry, HttpMethodName.GET).toExternalForm();
        } catch (CosClientException error) {
            throw imageStorageError();
        }
    }

    public String publicUrl(String key) {
        String host = cosClientConfig.getHost();
        if (host == null || host.isBlank()) {
            throw imageStorageError();
        }
        return host.replaceAll("/+$", "") + "/" + key;
    }

    public void uploadPublic(String key, byte[] content, String mimeType) {
        var metadata = new ObjectMetadata();
        metadata.setContentType(mimeType);
        metadata.setContentLength(content.length);
        var request = new PutObjectRequest(cosClientConfig.getBucket(), key, new ByteArrayInputStream(content), metadata);
        try {
            if (cosClient.putObject(request) == null) {
                throw imageStorageError();
            }
        } catch (CosClientException error) {
            throw imageStorageError();
        }
    }

    public void deletePublic(String key) {
        cosClient.deleteObject(cosClientConfig.getBucket(), key);
    }

    public void copyToPublic(String sourceKey, String publicKey) {
        try {
            var request = new CopyObjectRequest(privateBucket(), sourceKey, cosClientConfig.getBucket(), publicKey);
            if (cosClient.copyObject(request) == null) {
                throw imageStorageError();
            }
        } catch (CosClientException error) {
            throw imageStorageError();
        }
    }

    private String privateBucket() {
        String bucket = chatImages.privateBucket();
        if (bucket == null || bucket.isBlank() || bucket.equals(cosClientConfig.getBucket())) {
            throw imageStorageError();
        }
        return bucket;
    }

    private static BusinessException imageStorageError() {
        return new BusinessException(ErrorCode.OPERATION_ERROR, "图片存储暂不可用，请稍后重试");
    }

    /**
     * 上传对象
     *
     * @param key  唯一键
     * @param file 文件
     * @return 上传结果
     */
    public PutObjectResult putObject(String key, File file) {
        PutObjectRequest putObjectRequest = new PutObjectRequest(cosClientConfig.getBucket(), key, file);
        return cosClient.putObject(putObjectRequest);
    }

    /**
     * 上传文件到 COS 并返回访问 URL
     *
     * @param key  COS对象键（完整路径）
     * @param file 要上传的文件
     * @return 文件的访问URL，失败返回null
     */
    public String uploadFile(String key, File file) {
        PutObjectResult result = putObject(key, file);
        if (result != null) {
            String url = String.format("%s%s", cosClientConfig.getHost(), key);
            log.info("文件上传到 COS 成功：{} -> {}", file.getName(), url);
            return url;
        } else {
            log.error("文件上传到 COS 失败：{}，返回结果为空", file.getName());
            return null;
        }
    }
}

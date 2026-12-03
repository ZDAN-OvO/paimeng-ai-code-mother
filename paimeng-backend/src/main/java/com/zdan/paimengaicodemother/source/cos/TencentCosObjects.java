package com.zdan.paimengaicodemother.source.cos;

import com.qcloud.cos.exception.CosClientException;
import com.qcloud.cos.exception.CosServiceException;
import com.qcloud.cos.model.ObjectMetadata;
import com.qcloud.cos.model.PutObjectRequest;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.OptionalLong;

final class TencentCosObjects {

    static final long MAX_SINGLE_PUT_BYTES = 5L * 1024 * 1024 * 1024;

    private final PrivateCosClient client;
    private final String bucket;
    private final PrivateObjectKeys keys;

    TencentCosObjects(PrivateCosClient client, String bucket, PrivateObjectKeys keys) {
        this.client = client;
        this.bucket = bucket;
        this.keys = keys;
    }

    private OptionalLong size(String key) throws IOException {
        try {
            ObjectMetadata metadata = client.getObjectMetadata(bucket, key);
            if (metadata.getRawMetadataValue("Content-Length") == null) {
                throw new IOException("私有 COS HEAD 响应缺少对象长度");
            }
            return OptionalLong.of(metadata.getContentLength());
        } catch (CosServiceException e) {
            // HEAD 无错误体，SDK 只保留 HTTP 状态。要求腾讯云的请求 ID，排除普通代理的 404。
            if (missingObject(e) || (e.getStatusCode() == 404 && "404 Not Found".equals(e.getErrorCode())
                    && e.getRequestId() != null && !e.getRequestId().isBlank())) {
                return OptionalLong.empty();
            }
            throw failure("HEAD", e);
        } catch (CosClientException e) {
            throw failure("HEAD", e);
        }
    }

    static void requireUploadFile(Path source) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size() > MAX_SINGLE_PUT_BYTES) {
            throw new IOException("私有 COS 单次上传要求不超过 5 GiB 的常规文件");
        }
    }

    private static boolean missingObject(CosServiceException e) {
        return e.getStatusCode() == 404 && "NoSuchKey".equals(e.getErrorCode());
    }

    private static IOException failure(String operation, CosClientException e) {
        // SDK 异常可携带完整请求或服务端响应，不保留原始异常。
        if (e instanceof CosServiceException service && service.getStatusCode() > 0) {
            return new IOException("私有 COS " + operation + " 请求失败，HTTP " + service.getStatusCode());
        }
        return new IOException("私有 COS " + operation + " 请求结果未知");
    }

    static final class Backup implements PrivateObjectStore, AutoCloseable {

        private final TencentCosObjects objects;

        Backup(TencentCosObjects objects) {
            this.objects = objects;
        }

        @Override
        public Creation create(String key, Path source) throws IOException {
            String managedKey = objects.keys.forBackup(key);
            try {
                requireUploadFile(source);
            } catch (IOException invalidFile) {
                throw new CreationRejected("上传文件无法读取或不符合私有 COS 单次上传要求");
            }
            PutObjectRequest request = new PutObjectRequest(objects.bucket, managedKey, source.toFile());
            ObjectMetadata metadata = new ObjectMetadata();
            metadata.setContentType("application/octet-stream");
            metadata.setHeader("x-cos-forbid-overwrite", "true");
            request.setMetadata(metadata);
            try {
                objects.client.putObject(request);
                return Creation.CREATED;
            } catch (CosServiceException e) {
                if (e.getStatusCode() == 409 && "FileAlreadyExists".equals(e.getErrorCode())) {
                    return Creation.ALREADY_EXISTS;
                }
                if (rejectedPut(e)) {
                    throw new CreationRejected("私有 COS 拒绝创建对象，HTTP " + e.getStatusCode());
                }
                throw failure("PUT", e);
            } catch (CosClientException e) {
                throw failure("PUT", e);
            }
        }

        private static boolean rejectedPut(CosServiceException error) {
            if (error.getRequestId() == null || error.getRequestId().isBlank() || error.getErrorCode() == null) {
                return false;
            }
            return switch (error.getStatusCode()) {
                case 400 -> java.util.Set.of("InvalidArgument", "InvalidRequest", "BadDigest",
                        "InvalidDigest", "EntityTooLarge", "MissingContentLength").contains(error.getErrorCode());
                case 403 -> java.util.Set.of("AccessDenied", "InvalidAccessKeyId", "SignatureDoesNotMatch",
                        "RequestTimeTooSkewed", "ExpiredToken", "InvalidToken").contains(error.getErrorCode());
                case 404 -> "NoSuchBucket".equals(error.getErrorCode());
                default -> false;
            };
        }

        @Override
        public InputStream open(String key) throws IOException {
            try {
                InputStream content = objects.client.getObject(objects.bucket, objects.keys.forBackup(key)).getObjectContent();
                return new FilterInputStream(content) {
                    @Override
                    public int read() throws IOException {
                        try {
                            return in.read();
                        } catch (CosClientException e) {
                            throw failure("GET", e);
                        }
                    }

                    @Override
                    public int read(byte[] bytes, int offset, int length) throws IOException {
                        try {
                            return in.read(bytes, offset, length);
                        } catch (CosClientException e) {
                            throw failure("GET", e);
                        }
                    }
                };
            } catch (CosServiceException e) {
                if (missingObject(e)) {
                    throw new NoSuchFileException("私有 COS 对象");
                }
                throw failure("GET", e);
            } catch (CosClientException e) {
                throw failure("GET", e);
            }
        }

        @Override
        public OptionalLong size(String key) throws IOException {
            return objects.size(objects.keys.forBackup(key));
        }

        @Override
        public void close() {
            objects.client.shutdown();
        }
    }

    static final class Cleanup implements PrivateObjectCleanup, AutoCloseable {

        private final TencentCosObjects objects;

        Cleanup(TencentCosObjects objects) {
            this.objects = objects;
        }

        @Override
        public void delete(String key) throws IOException {
            try {
                objects.client.deleteObject(objects.bucket, objects.keys.forCleanup(key));
            } catch (CosServiceException e) {
                if (!missingObject(e)) {
                    throw failure("DELETE", e);
                }
            } catch (CosClientException e) {
                throw failure("DELETE", e);
            }
        }

        @Override
        public OptionalLong size(String key) throws IOException {
            return objects.size(objects.keys.forCleanup(key));
        }

        @Override
        public void close() {
            objects.client.shutdown();
        }
    }
}

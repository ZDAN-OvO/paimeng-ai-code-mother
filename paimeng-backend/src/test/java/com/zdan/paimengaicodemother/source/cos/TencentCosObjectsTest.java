package com.zdan.paimengaicodemother.source.cos;

import com.qcloud.cos.ClientConfig;
import com.qcloud.cos.auth.BasicCOSCredentials;
import com.qcloud.cos.endpoint.UserSpecifiedEndpointBuilder;
import com.qcloud.cos.http.HttpProtocol;
import com.qcloud.cos.region.Region;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.http.Header;
import org.apache.http.HttpEntityEnclosingRequest;
import org.apache.http.HttpRequest;
import org.apache.http.HttpResponse;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.impl.bootstrap.HttpServer;
import org.apache.http.impl.bootstrap.ServerBootstrap;
import org.apache.http.util.EntityUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.zdan.paimengaicodemother.source.cos.PrivateObjectStore.Creation.ALREADY_EXISTS;
import static com.zdan.paimengaicodemother.source.cos.PrivateObjectStore.Creation.CREATED;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ExtendWith(OutputCaptureExtension.class)
class TencentCosObjectsTest {

    private static final String PREFIX = "test/source";
    private static final String BUNDLE = PREFIX + "/backups/app/repo/attempt/history.bundle";
    private static final String TOMBSTONE = PREFIX + "/tombstones/app/repo.json";
    private static final String BACKUP_ID = "local-backup-id";
    private static final String CLEANUP_ID = "local-cleanup-id";
    private static final String FIXTURE_SECRET = "local-fake-secret";

    @TempDir
    Path temp;

    @Test
    void signsConditionalPutAndReadsBytesThroughSdk() throws Exception {
        try (LoopbackCos server = new LoopbackCos();
             TencentCosObjects.Backup backup = new TencentCosObjects.Backup(server.client(BACKUP_ID));
             TencentCosObjects.Cleanup cleanup = new TencentCosObjects.Cleanup(server.client(CLEANUP_ID))) {
            byte[] original = {0, 102, -20, 127};
            Path source = Files.write(temp.resolve("source"), original);
            Path other = Files.write(temp.resolve("other"), new byte[]{1, 2, 3, 4});

            assertEquals(OptionalLong.empty(), backup.size(BUNDLE));
            assertThrows(NoSuchFileException.class, () -> backup.open(BUNDLE));
            assertEquals(CREATED, backup.create(BUNDLE, source));
            assertEquals(CREATED, backup.create(TOMBSTONE, source));
            assertEquals(ALREADY_EXISTS, backup.create(BUNDLE, other));
            try (InputStream object = backup.open(BUNDLE)) {
                assertArrayEquals(original, object.readAllBytes());
            }
            assertEquals(OptionalLong.of(original.length), backup.size(BUNDLE));
            assertEquals(OptionalLong.of(original.length), cleanup.size(BUNDLE));
            assertThrows(IllegalArgumentException.class, () -> cleanup.delete(TOMBSTONE));
            assertThrows(IllegalArgumentException.class, () -> cleanup.delete(PREFIX + "/backups-other/object"));
            cleanup.delete(BUNDLE);
            cleanup.delete(BUNDLE);
            assertEquals(OptionalLong.empty(), cleanup.size(BUNDLE));
            assertEquals(OptionalLong.of(original.length), backup.size(TOMBSTONE));
        }
    }

    @Test
    void resolvesLostPutAndDeleteReceiptsByOriginalKey(CapturedOutput output) throws Exception {
        try (LoopbackCos server = new LoopbackCos();
             TencentCosObjects.Backup backup = new TencentCosObjects.Backup(server.client(BACKUP_ID));
             TencentCosObjects.Cleanup cleanup = new TencentCosObjects.Cleanup(server.client(CLEANUP_ID))) {
            byte[] original = {11, 12, 13};
            Path source = Files.write(temp.resolve("source"), original);
            server.dropNextPutReceipt.set(true);
            IOException failure = assertThrows(IOException.class, () -> backup.create(BUNDLE, source));
            assertEquals("私有 COS PUT 请求结果未知", failure.getMessage());
            assertEquals(ALREADY_EXISTS, backup.create(BUNDLE, source));
            try (InputStream object = backup.open(BUNDLE)) {
                assertArrayEquals(original, object.readAllBytes());
            }
            server.dropDeleteReceipts.set(true);
            assertThrows(IOException.class, () -> cleanup.delete(BUNDLE));
            assertEquals(OptionalLong.empty(), cleanup.size(BUNDLE));
            assertFalse(output.getAll().contains("q-signature="));
            assertFalse(output.getAll().contains(BACKUP_ID));
            assertFalse(output.getAll().contains(CLEANUP_ID));
            assertFalse(output.getAll().contains(FIXTURE_SECRET));
        }
    }

    @Test
    void distinguishesPermissionFailuresAndUnrelatedConflicts() throws Exception {
        try (LoopbackCos server = new LoopbackCos();
             TencentCosObjects.Backup backup = new TencentCosObjects.Backup(server.client(BACKUP_ID))) {
            Path source = Files.write(temp.resolve("source"), new byte[0]);

            assertEquals(CREATED, backup.create(BUNDLE, source));
            assertEquals(OptionalLong.of(0), backup.size(BUNDLE));
            assertEquals("私有 COS HEAD 请求失败，HTTP 403",
                    assertThrows(IOException.class, () -> backup.size(PREFIX + "/backups/denied")).getMessage());
            assertEquals("私有 COS HEAD 请求失败，HTTP 404",
                    assertThrows(IOException.class, () -> backup.size(PREFIX + "/backups/proxy")).getMessage());
            assertEquals("私有 COS GET 请求失败，HTTP 404",
                    assertThrows(IOException.class, () -> backup.open(PREFIX + "/backups/wrong-bucket")).getMessage());
            assertThrows(PrivateObjectStore.CreationRejected.class,
                    () -> backup.create(PREFIX + "/backups/denied", source));
            assertEquals("私有 COS PUT 请求失败，HTTP 409",
                    assertThrows(IOException.class, () -> backup.create(PREFIX + "/backups/locked", source)).getMessage());
        }
    }

    private static final class LoopbackCos implements AutoCloseable {

        private final HttpServer server;
        private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        private final AtomicBoolean dropNextPutReceipt = new AtomicBoolean();
        private final AtomicBoolean dropDeleteReceipts = new AtomicBoolean();

        LoopbackCos() throws IOException {
            // SDK 5.6.227 依赖响应头的拼写。测试服务按腾讯云文档发送 Content-Length 和 x-cos-request-id。
            server = ServerBootstrap.bootstrap()
                    .setLocalAddress(InetAddress.getByName("127.0.0.1"))
                    .registerHandler("*", (request, response, context) -> handle(request, response))
                    .create();
            server.start();
        }

        TencentCosObjects client(String id) {
            String endpoint = "127.0.0.1:" + server.getLocalPort();
            ClientConfig config = new ClientConfig(new Region("ap-guangzhou"));
            config.setHttpProtocol(HttpProtocol.http);
            config.setEndpointBuilder(new UserSpecifiedEndpointBuilder(endpoint, endpoint));
            config.setConnectionTimeout(2_000);
            config.setSocketTimeout(2_000);
            config.setRequestTimeOutEnable(true);
            config.setRequestTimeout(5_000);
            config.setMaxErrorRetry(0);
            config.setErrorLogStatusCodeThresh(Integer.MAX_VALUE);
            return new TencentCosObjects(new PrivateCosClient(new BasicCOSCredentials(id, FIXTURE_SECRET), config),
                    "local-fixture-1234567890", new PrivateObjectKeys(PREFIX));
        }

        private void handle(HttpRequest request, HttpResponse response) throws IOException {
            URI uri = URI.create(request.getRequestLine().getUri());
            String key = uri.getPath().substring(1);
            if (key.endsWith("/proxy")) {
                response.setStatusCode(404);
                return;
            }
            response.setHeader("x-cos-request-id", "local-response");
            switch (request.getRequestLine().getMethod()) {
                case "PUT" -> put(request, response, uri, key);
                case "HEAD" -> head(response, key);
                case "GET" -> get(response, key);
                case "DELETE" -> delete(request, response, key);
                default -> response.setStatusCode(405);
            }
        }

        private void put(HttpRequest request, HttpResponse response, URI uri, String key) throws IOException {
            byte[] body = EntityUtils.toByteArray(((HttpEntityEnclosingRequest) request).getEntity());
            String authorization = header(request, "Authorization");
            boolean privateWrite = authorization != null
                    && authorization.contains("q-ak=" + BACKUP_ID + "&")
                    && authorization.contains("x-cos-forbid-overwrite")
                    && "true".equals(header(request, "x-cos-forbid-overwrite"))
                    && header(request, "x-cos-acl") == null
                    && uri.getRawQuery() == null;
            if (!privateWrite || key.endsWith("/denied")) {
                error(response, 403, "AccessDenied");
            } else if (key.endsWith("/locked")) {
                error(response, 409, "ObjectLocked");
            } else if (objects.putIfAbsent(key, body) != null) {
                error(response, 409, "FileAlreadyExists");
            } else if (dropNextPutReceipt.getAndSet(false)) {
                throw new IOException("测试主动关闭响应");
            } else {
                setETag(response, body);
                response.setStatusCode(200);
            }
        }

        private void head(HttpResponse response, String key) {
            if (key.endsWith("/denied")) {
                response.setStatusCode(403);
                return;
            }
            byte[] bytes = objects.get(key);
            if (bytes == null) {
                response.setStatusCode(404);
                return;
            }
            response.setEntity(new ByteArrayEntity(bytes));
            response.setStatusCode(200);
        }

        private void get(HttpResponse response, String key) {
            byte[] bytes = objects.get(key);
            if (bytes == null) {
                error(response, 404, key.endsWith("/wrong-bucket") ? "NoSuchBucket" : "NoSuchKey");
                return;
            }
            setETag(response, bytes);
            response.setEntity(new ByteArrayEntity(bytes));
            response.setStatusCode(200);
        }

        private void delete(HttpRequest request, HttpResponse response, String key) throws IOException {
            String authorization = header(request, "Authorization");
            if (authorization == null || !authorization.contains("q-ak=" + CLEANUP_ID + "&")) {
                error(response, 403, "AccessDenied");
                return;
            }
            objects.remove(key);
            // HTTP 层可能自动重发幂等 DELETE，持续丢弃该阶段的回执。
            if (dropDeleteReceipts.get()) {
                throw new IOException("测试主动关闭响应");
            }
            response.setStatusCode(204);
        }

        private static String header(HttpRequest request, String name) {
            Header header = request.getFirstHeader(name);
            return header == null ? null : header.getValue();
        }

        private static void setETag(HttpResponse response, byte[] bytes) {
            response.setHeader("ETag", "\"" + DigestUtils.md5Hex(bytes) + "\"");
        }

        private static void error(HttpResponse response, int status, String code) {
            // 有错误正文时，COS SDK 从 XML 的 RequestId 读取请求标识。
            byte[] body = ("<Error><Code>" + code + "</Code><RequestId>local-response</RequestId></Error>")
                    .getBytes(StandardCharsets.UTF_8);
            response.setEntity(new ByteArrayEntity(body, org.apache.http.entity.ContentType.APPLICATION_XML));
            response.setStatusCode(status);
        }

        @Override
        public void close() {
            server.shutdown(1, TimeUnit.SECONDS);
        }
    }
}

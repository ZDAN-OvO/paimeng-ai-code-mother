package com.zdan.paimengaicodemother.service;

import com.qcloud.cos.COSClient;
import com.qcloud.cos.exception.CosClientException;
import com.qcloud.cos.http.HttpMethodName;
import com.qcloud.cos.model.COSObject;
import com.qcloud.cos.model.COSObjectInputStream;
import com.qcloud.cos.model.CopyObjectRequest;
import com.qcloud.cos.model.CopyObjectResult;
import com.qcloud.cos.model.PutObjectRequest;
import com.qcloud.cos.model.PutObjectResult;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.config.CosClientConfig;
import com.zdan.paimengaicodemother.controller.ChatImageController;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.manager.CosManager;
import com.zdan.paimengaicodemother.mapper.UserImageAttachmentMapper;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.model.entity.UserImageAttachment;
import com.zdan.paimengaicodemother.model.vo.ChatImageVO;
import com.zdan.paimengaicodemother.utils.ImageHeaderInspector;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Date;
import java.util.UUID;
import java.util.zip.CRC32;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ChatImageServiceTest {
    private static final long USER_ID = 101;
    private static final byte[] WEBP = HexFormat.of()
            .parseHex("524946461c000000574542505650384c0f0000002f024000000710058cfe0722a2ff0100");
    private static final String PRIVATE_BUCKET = "fake-private-1250000000";
    private static final String PUBLIC_BUCKET = "fake-public-1250000000";
    private static final String SIGNED_URL = "https://private.example.invalid/sample?q-signature=fake";
    private final CosManager cos = mock(CosManager.class);
    private final UserImageAttachmentMapper images = mock(UserImageAttachmentMapper.class);
    private final ChatImageService service = new ChatImageService(cos, images);

    @ParameterizedTest
    @ValueSource(strings = {"png", "jpeg", "gif", "webp"})
    void uploadsTheDetectedImageFormatAndCleansItsTemporaryFile(String format) throws Exception {
        byte[] bytes = sample(format);
        var temporary = ArgumentCaptor.forClass(File.class);
        doAnswer(call -> {
            File file = call.getArgument(1);
            assertThat(Files.readAllBytes(file.toPath())).isEqualTo(bytes);
            return null;
        }).when(cos).uploadPrivate(anyString(), any(File.class), anyString());

        var result = service.upload(USER_ID, file(bytes));
        assertThat(result.mimeType()).isEqualTo("image/" + format);
        assertThat(result.sizeBytes()).isEqualTo(bytes.length);
        assertThat(result.width()).isEqualTo(3);
        assertThat(result.height()).isEqualTo(2);
        assertThat(result.url()).isEqualTo(ChatImageVO.contentUrl(result.id()));
        var row = ArgumentCaptor.forClass(UserImageAttachment.class);
        verify(images).insert(row.capture());
        assertThat(row.getValue().appId()).isNull();
        assertThat(row.getValue().userId()).isEqualTo(USER_ID);
        assertThat(row.getValue().objectKey()).matches("chat-attachments/\\d{4}/\\d{2}/\\d{2}/[0-9a-f-]+\\."
                + (format.equals("jpeg") ? "jpg" : format));
        verify(cos).uploadPrivate(eq(row.getValue().objectKey()), temporary.capture(), eq(result.mimeType()));
        assertThat(temporary.getValue()).doesNotExist();
    }

    @Test
    void rejectsOversizedWrongFormatAndDamagedHeadersBeforeAnyStorageAccess() throws Exception {
        byte[] badPng = sample("png");
        badPng[24] = 2;
        byte[] overPixels = pngWithDimensions(8000, 6000);
        byte[] overSide = pngWithDimensions(16001, 1);
        byte[] brokenWebp = WEBP.clone();
        brokenWebp[16] = 100;
        for (var bad : new byte[][]{new byte[0], new byte[5 * 1024 * 1024 + 1], "<svg/>".getBytes(), badPng,
                overPixels, overSide, brokenWebp, Arrays.copyOf(sample("png"), 33), Arrays.copyOf(sample("jpeg"), 12),
                Arrays.copyOf(sample("gif"), 12)}) {
            assertThatThrownBy(() -> service.upload(USER_ID, file(bad))).isInstanceOf(BusinessException.class);
        }
        verifyNoInteractions(cos, images);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsJpegTruncatedInsideTheScanBeforeAnyStorageAccess(boolean progressive) throws Exception {
        byte[] jpeg = progressive ? progressiveJpeg() : sample("jpeg");
        assertThat(ImageHeaderInspector.inspect(jpeg))
                .isEqualTo(new ImageHeaderInspector.Header("image/jpeg", "jpg", 3, 2));
        assertThat(Arrays.copyOfRange(jpeg, jpeg.length - 2, jpeg.length))
                .containsExactly((byte) 0xff, (byte) 0xd9);
        for (int missing : new int[]{2, 4}) {
            byte[] truncated = Arrays.copyOf(jpeg, jpeg.length - missing);
            assertThatThrownBy(() -> service.upload(USER_ID, file(truncated)))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("图片损坏");
        }
        verifyNoInteractions(cos, images);
    }

    @Test
    void onlyTheOwnerCanFetchBytesAndNoCorsReadsNeverOpenAnObject() throws Exception {
        var userService = mock(UserService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new ChatImageController(service, userService)).build();
        var owner = User.builder().id(USER_ID).build();
        String key = "chat-attachments/" + UUID.randomUUID() + ".webp";
        var row = new UserImageAttachment(1, USER_ID, null, key, null, null, null, "image/webp", WEBP.length, 3, 2);
        when(userService.getLoginUser(any())).thenThrow(new BusinessException(ErrorCode.NOT_LOGIN_ERROR))
                .thenReturn(owner, owner);
        when(images.owned(2, USER_ID)).thenThrow(new BusinessException(ErrorCode.NO_AUTH_ERROR));
        when(images.owned(1, USER_ID)).thenReturn(row);
        var stream = new ByteArrayInputStream(WEBP) {
            @Override
            public void close() {
                closed = true;
            }

            private boolean closed;
        };
        when(cos.openPrivate(key)).thenReturn(stream);

        mvc.perform(get("/app/chat/images/1/content").header("Sec-Fetch-Mode", "no-cors"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/app/chat/images/1/content")).andExpect(status().isUnauthorized());
        mvc.perform(get("/app/chat/images/2/content")).andExpect(status().isNotFound());
        verifyNoInteractions(cos);
        mvc.perform(get("/app/chat/images/1/content").header("Sec-Fetch-Mode", "cors"))
                .andExpect(status().isOk()).andExpect(content().contentType("image/webp"))
                .andExpect(header().string("Content-Length", Integer.toString(WEBP.length)))
                .andExpect(header().string("Cache-Control", "private, no-store"))
                .andExpect(content().bytes(WEBP));
        assertThat(stream.closed).isTrue();
    }

    @Test
    void cosUsesThePrivateBucketForUploadReadAndSigningAndCopiesToThePublicBucket() throws Exception {
        var client = mock(COSClient.class);
        var realManager = cosManager(client, PRIVATE_BUCKET);
        var file = Files.createTempFile("paimeng-test-image-", ".webp");
        try {
            Files.write(file, WEBP);
            when(client.putObject(any(PutObjectRequest.class))).thenReturn(new PutObjectResult());
            realManager.uploadPrivate("private-key", file.toFile(), "image/webp");
            var put = ArgumentCaptor.forClass(PutObjectRequest.class);
            verify(client).putObject(put.capture());
            assertThat(put.getValue().getBucketName()).isEqualTo(PRIVATE_BUCKET);
            assertThat(put.getValue().getMetadata().getContentType()).isEqualTo("image/webp");
            assertThat(put.getValue().getMetadata().getContentLength()).isEqualTo(WEBP.length);
        } finally {
            Files.deleteIfExists(file);
        }
        var object = new COSObject();
        var content = mock(COSObjectInputStream.class);
        object.setObjectContent(content);
        when(client.getObject(PRIVATE_BUCKET, "private-key")).thenReturn(object);
        assertThat(realManager.openPrivate("private-key")).isSameAs(content);

        when(client.generatePresignedUrl(eq(PRIVATE_BUCKET), eq("private-key"), any(Date.class), eq(HttpMethodName.GET)))
                .thenReturn(URI.create(SIGNED_URL).toURL());
        var start = Instant.now();
        assertThat(realManager.signPrivate("private-key")).isEqualTo(SIGNED_URL);
        var expiry = ArgumentCaptor.forClass(Date.class);
        verify(client).generatePresignedUrl(eq(PRIVATE_BUCKET), eq("private-key"), expiry.capture(),
                eq(HttpMethodName.GET));
        assertThat(expiry.getValue().toInstant()).isBetween(start.plusSeconds(899), start.plusSeconds(901));

        when(client.copyObject(any(CopyObjectRequest.class))).thenReturn(new CopyObjectResult());
        realManager.copyToPublic("private-key", "public-assets/photo.webp");
        var copy = ArgumentCaptor.forClass(CopyObjectRequest.class);
        verify(client).copyObject(copy.capture());
        assertThat(copy.getValue().getSourceBucketName()).isEqualTo(PRIVATE_BUCKET);
        assertThat(copy.getValue().getDestinationBucketName()).isEqualTo(PUBLIC_BUCKET);
        assertThat(copy.getValue().getDestinationKey()).isEqualTo("public-assets/photo.webp");
        assertThat(realManager.publicUrl("public-assets/photo.webp"))
                .isEqualTo("https://public.example.invalid/public-assets/photo.webp");
    }

    @Test
    void cosFailsClosedWhenBucketsMatchAndDropsPrivateDetailsFromSdkFailures() {
        var client = mock(COSClient.class);
        assertThatThrownBy(() -> cosManager(client, PUBLIC_BUCKET).openPrivate("private-key"))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(client);
        when(client.getObject(PRIVATE_BUCKET, "private-key")).thenThrow(new CosClientException(SIGNED_URL));
        assertThatThrownBy(() -> cosManager(client, PRIVATE_BUCKET).openPrivate("private-key"))
                .isInstanceOf(BusinessException.class).hasMessageNotContaining("q-signature").hasNoCause();
    }

    private static CosManager cosManager(COSClient client, String privateBucket) {
        var config = new CosClientConfig();
        config.setBucket(PUBLIC_BUCKET);
        config.setHost("https://public.example.invalid/");
        var manager = new CosManager();
        ReflectionTestUtils.setField(manager, "cosClient", client);
        ReflectionTestUtils.setField(manager, "cosClientConfig", config);
        ReflectionTestUtils.setField(manager, "chatImages", new ChatImageProperties(privateBucket, 900));
        return manager;
    }

    private static MockMultipartFile file(byte[] bytes) {
        // 由文件头判定 MIME，不能相信浏览器提交的文件名或 Content-Type。
        return new MockMultipartFile("file", "upload.png", "image/png", bytes);
    }

    private static byte[] sample(String format) throws Exception {
        if (format.equals("webp")) {
            return WEBP;
        }
        var bytes = new ByteArrayOutputStream();
        assertThat(ImageIO.write(new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), format, bytes)).isTrue();
        return bytes.toByteArray();
    }

    private static byte[] progressiveJpeg() throws Exception {
        var bytes = new ByteArrayOutputStream();
        var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (var output = ImageIO.createImageOutputStream(bytes)) {
            var params = writer.getDefaultWriteParam();
            params.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
            writer.setOutput(output);
            var image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
            writer.write(null, new IIOImage(image, null, null), params);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    private static byte[] pngWithDimensions(int width, int height) throws Exception {
        byte[] png = sample("png");
        var header = ByteBuffer.wrap(png);
        header.putInt(16, width).putInt(20, height);
        var crc = new CRC32();
        crc.update(png, 12, 17);
        header.putInt(29, (int) crc.getValue());
        return png;
    }
}

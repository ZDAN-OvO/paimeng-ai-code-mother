package com.zdan.paimengaicodemother.manager;

import com.qcloud.cos.COSClient;
import com.qcloud.cos.exception.CosClientException;
import com.qcloud.cos.model.PutObjectRequest;
import com.qcloud.cos.model.PutObjectResult;
import com.zdan.paimengaicodemother.config.CosClientConfig;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserProfileCosTest {
    private static final String BUCKET = "public-bucket-0000000";
    private static final String AVATAR_KEY = "avatars/da11dd2a-7c08-4b83-be63-47c6e74172c1.png";
    private final COSClient sdk = mock(COSClient.class);
    private final CosManager cos = new CosManager();

    @BeforeEach
    void configure() {
        var config = new CosClientConfig();
        config.setBucket(BUCKET);
        config.setHost("https://public.example.test/");
        ReflectionTestUtils.setField(cos, "cosClientConfig", config);
        ReflectionTestUtils.setField(cos, "cosClient", sdk);
    }

    @Test
    void uploadsAndDeletesTheGeneratedKeyInThePublicBucket() throws Exception {
        when(sdk.putObject(any(PutObjectRequest.class))).thenReturn(new PutObjectResult());
        byte[] content = {1, 2, 3};
        cos.uploadPublic(AVATAR_KEY, content, "image/png");
        cos.deletePublic(AVATAR_KEY);

        var captured = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(sdk).putObject(captured.capture());
        var request = captured.getValue();
        assertThat(request.getBucketName()).isEqualTo(BUCKET);
        assertThat(request.getKey()).isEqualTo(AVATAR_KEY);
        assertThat(request.getMetadata().getContentType()).isEqualTo("image/png");
        assertThat(request.getMetadata().getContentLength()).isEqualTo(content.length);
        assertThat(request.getInputStream().readAllBytes()).isEqualTo(content);
        assertThat(cos.publicUrl(AVATAR_KEY)).isEqualTo("https://public.example.test/" + AVATAR_KEY);
        verify(sdk).deleteObject(BUCKET, AVATAR_KEY);
    }

    @Test
    void treatsEmptyResultOrSdkExceptionAsUploadFailure() {
        when(sdk.putObject(any(PutObjectRequest.class))).thenReturn(null)
                .thenThrow(new CosClientException("测试故障"));

        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> cos.uploadPublic(AVATAR_KEY, new byte[]{1}, "image/png"))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getCode()).isEqualTo(ErrorCode.OPERATION_ERROR.getCode()));
        }
    }
}

package com.zdan.paimengaicodemother.source.cos;

import com.qcloud.cos.COSClient;
import com.qcloud.cos.ClientConfig;
import com.qcloud.cos.auth.COSCredentials;
import com.qcloud.cos.http.CosHttpRequest;
import com.qcloud.cos.http.HttpMethodName;
import com.qcloud.cos.internal.CosServiceRequest;

/** SDK 的传输错误会打印请求的 toString，私有对象请求只输出方法。 */
final class PrivateCosClient extends COSClient {

    PrivateCosClient(COSCredentials credentials, ClientConfig config) {
        super(credentials, config);
        config.setPrintShutdownStackTrace(false);
    }

    @Override
    protected <T extends CosServiceRequest> CosHttpRequest<T> createRequest(
            String bucket, String key, T request, HttpMethodName method) {
        CosHttpRequest<T> original = super.createRequest(bucket, key, request, method);
        CosHttpRequest<T> redacted = new CosHttpRequest<>(request) {
            @Override
            public String toString() {
                return "私有 COS " + getHttpMethod();
            }
        };
        redacted.setBucketName(original.getBucketName());
        redacted.setEndpoint(original.getEndpoint());
        redacted.setResourcePath(original.getResourcePath());
        redacted.setProtocol(original.getProtocol());
        redacted.setHttpMethod(original.getHttpMethod());
        redacted.setHeaders(original.getHeaders());
        redacted.setParameters(original.getParameters());
        redacted.setProgressListener(original.getProgressListener());
        return redacted;
    }
}

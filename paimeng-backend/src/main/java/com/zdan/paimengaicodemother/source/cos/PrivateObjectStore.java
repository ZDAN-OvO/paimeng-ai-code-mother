package com.zdan.paimengaicodemother.source.cos;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.OptionalLong;

/** 备份角色对私有对象的访问。键由服务端生成并持久化。 */
public interface PrivateObjectStore {

    enum Creation {
        CREATED,
        ALREADY_EXISTS
    }

    /** 客户端没有发送 PUT，或对象存储明确拒绝创建。 */
    final class CreationRejected extends IOException {
        public CreationRejected(String message) {
            super(message);
        }
    }

    /**
     * 从已定稿的常规文件流式创建对象。文件在调用期间必须保持不变。
     * ALREADY_EXISTS 只说明该键已存在。收到该结果或传输失败后，按原键回读并校验长度和 SHA-256。明确拒绝抛 CreationRejected。
     */
    Creation create(String key, Path source) throws IOException;

    /** 流式读取完整对象。调用方关闭流并验证实际字节，明确缺失时抛 NoSuchFileException。 */
    InputStream open(String key) throws IOException;

    /** HEAD 返回已存在对象的长度，明确缺失时返回空值。权限或传输故障会抛出异常。 */
    OptionalLong size(String key) throws IOException;
}

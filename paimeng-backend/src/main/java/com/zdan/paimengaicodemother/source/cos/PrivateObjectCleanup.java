package com.zdan.paimengaicodemother.source.cos;

import java.io.IOException;
import java.util.OptionalLong;

/** 清理角色仅访问可清理前缀。调用方须先检查引用、登记删除并保证该键永久停止写入。 */
public interface PrivateObjectCleanup {

    /** 删除已登记的键。成功或响应未知后都应按原键检查 size，确认缺失后才结算。 */
    void delete(String key) throws IOException;

    /** HEAD 返回对象长度或确认缺失。权限或传输故障会抛出异常。 */
    OptionalLong size(String key) throws IOException;
}

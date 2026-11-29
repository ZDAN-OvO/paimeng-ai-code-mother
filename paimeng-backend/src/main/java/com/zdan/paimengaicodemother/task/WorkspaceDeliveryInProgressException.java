package com.zdan.paimengaicodemother.task;

import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;

public class WorkspaceDeliveryInProgressException extends BusinessException {
    public WorkspaceDeliveryInProgressException() {
        super(ErrorCode.OPERATION_ERROR, "生成结果正在交付，请稍后重试");
    }
}
